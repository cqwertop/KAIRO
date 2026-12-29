package com.kairo.standalone;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Waits for "Hey Jarvis" while KAIRO isn't open, then listens, asks the AI and speaks the answer.
 *
 * The wake word is found on the phone; that audio is never stored or sent anywhere. Android only lets an app use the
 * microphone in the background through a service like this one, with a notification showing, started from the app.
 */
public class WakeService extends Service {
    static final String SETTING = "wake";
    private static final String TAG = "KairoWake", STOP = "com.kairo.standalone.STOP_WAKE", CHANNEL = "wake";
    private static final int NOTIFICATION = 7, RESUME_NOTIFICATION = 8;
    private static final Object LOCK = new Object();
    private static boolean appListening;      // the app's own Speak button is using the microphone

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean alive;
    private boolean talking;                  // between hearing "Hey Jarvis" and finishing the answer (guarded by LOCK)
    private Thread listener;
    private PowerManager.WakeLock wakeLock;
    private SpeechRecognizer recognizer;
    private TextToSpeech voice;
    private boolean voiceReady, followUp;
    private AudioFocusRequest focus;
    private ToneGenerator tone;
    private int turn;                         // tells a late callback from an earlier turn apart

    static boolean micAllowed(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    /** Starts listening if the user has turned it on. Call while KAIRO is on screen. */
    static void startIfOn(Context context) {
        if (!Kairo.get(context).prefs.getBoolean(SETTING, false) || !micAllowed(context)) return;
        try {
            context.startForegroundService(new Intent(context, WakeService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't start listening", e);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, WakeService.class));
    }

    /** The app is about to use the microphone itself (or has finished). */
    static void setAppListening(boolean value) {
        synchronized (LOCK) {
            appListening = value;
            LOCK.notifyAll();
        }
    }

    // ------------------------------------------------------------------ service
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            Kairo.get(this).prefs.edit().putBoolean(SETTING, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            Notification notification = notification("Say \"Hey Jarvis\"");
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION, notification);
            }
        } catch (RuntimeException e) {
            // Android restarted the service in the background, where it isn't allowed the microphone.
            Log.w(TAG, "Not allowed to listen from the background", e);
            askToResume(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        getSystemService(NotificationManager.class).cancel(RESUME_NOTIFICATION);
        if (!alive) begin();
        return START_STICKY;
    }

    private void begin() {
        alive = true;
        wakeLock = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kairo:wake");
        wakeLock.acquire();
        voice = new TextToSpeech(this, result -> voiceReady = result == TextToSpeech.SUCCESS);
        voice.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {
            }

            @Override
            public void onDone(String id) {
                main.post(() -> spoken(id));
            }

            @Override
            public void onError(String id) {
                main.post(() -> spoken(id));
            }

            @Override
            public void onStop(String id, boolean interrupted) {
                main.post(() -> spoken(id));
            }
        });
        listener = new Thread(this::waitForWakeWord, "kairo-wake");
        listener.start();
    }

    @Override
    public void onDestroy() {
        alive = false;
        turn++;
        main.removeCallbacksAndMessages(null);
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
        stopRecognizer();
        dropFocus();
        if (voice != null) voice.shutdown();
        if (tone != null) tone.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    private static NotificationManager channel(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Hey Jarvis", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Shown while KAIRO is listening for \"Hey Jarvis\"");
        manager.createNotificationChannel(channel);
        return manager;
    }

    private static PendingIntent openApp(Context context) {
        return PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification notification(String text) {
        channel(this);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, WakeService.class).setAction(STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_kairo).setContentTitle("KAIRO")
                .setContentText(text).setContentIntent(openApp(this)).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Turn off", stop).build()).build();
    }

    private void status(String text) {
        if (alive) getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(text));
    }

    /** Android doesn't let an app start using the microphone by itself after a restart, so ask for a tap. */
    static void askToResume(Context context) {
        channel(context).notify(RESUME_NOTIFICATION, new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_kairo).setContentTitle("\"Hey Jarvis\" is paused")
                .setContentText("Tap to turn it back on").setContentIntent(openApp(context)).setAutoCancel(true).build());
    }

    // ------------------------------------------------------------------ waiting for the wake word
    private byte[] model(String name) throws Exception {
        try (InputStream in = getAssets().open("wake/" + name + ".onnx")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return bytes.toByteArray();
        }
    }

    private void waitForWakeWord() {
        try (WakeDetector detector = new WakeDetector(model("melspectrogram"), model("embedding_model"), model("hey_jarvis"))) {
            while (alive) {
                synchronized (LOCK) {
                    while (alive && (talking || appListening)) LOCK.wait();
                }
                if (alive && !listenOnce(detector) && alive) Thread.sleep(3000);  // microphone in use: try again soon
            }
        } catch (Throwable e) {
            Log.e(TAG, "Wake word detection stopped", e);
            main.post(this::stopSelf);
        }
    }

    /** Listens until the wake word is heard or the microphone is needed elsewhere. False = the microphone failed. */
    private boolean listenOnce(WakeDetector detector) throws Exception {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false;
        int size = Math.max(AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                WakeDetector.CHUNK * 2 * 8);
        AudioRecord microphone = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
        try {
            if (microphone.getState() != AudioRecord.STATE_INITIALIZED) return false;
            microphone.startRecording();
            if (microphone.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return false;
            Log.i(TAG, "Listening for Hey Jarvis");
            detector.reset();
            short[] chunk = new short[WakeDetector.CHUNK];
            while (alive) {
                synchronized (LOCK) {
                    if (talking || appListening) return true;
                }
                for (int read = 0; read < chunk.length; ) {
                    int count = microphone.read(chunk, read, chunk.length - read);
                    if (count <= 0) return false;
                    read += count;
                }
                if (detector.feed(chunk) < WakeDetector.THRESHOLD) continue;
                if (!mayAnswer()) {
                    detector.reset();
                    continue;
                }
                synchronized (LOCK) {
                    talking = true;
                }
                main.post(this::heardWakeWord);
                return true;
            }
            return true;
        } finally {
            microphone.release();
        }
    }

    private boolean mayAnswer() {
        return Kairo.get(this).prefs.getBoolean("wake_locked", true)
                || !((KeyguardManager) getSystemService(KEYGUARD_SERVICE)).isKeyguardLocked();
    }

    // ------------------------------------------------------------------ one conversation
    private void heardWakeWord() {
        if (!alive) return;
        Log.i(TAG, "Heard Hey Jarvis");
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build();
        getSystemService(AudioManager.class).requestAudioFocus(focus);
        try {
            if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 70);
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 150);
        } catch (RuntimeException e) {
            Log.w(TAG, "No tone", e);
        }
        int current = ++turn;
        main.postDelayed(() -> {
            if (alive && current == turn) listenToRequest();
        }, 250);
    }

    private void listenToRequest() {
        stopRecognizer();
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say("Speech recognition isn't available on this phone.", false);
            return;
        }
        status("Listening...");
        int current = ++turn;
        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onResults(Bundle results) {
                if (current != turn) return;
                ArrayList<String> heard = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                stopRecognizer();
                String text = heard == null || heard.isEmpty() ? "" : heard.get(0).trim();
                if (text.isEmpty()) finishTurn();
                else ask(text);
            }

            @Override
            public void onError(int error) {
                if (current != turn) return;
                Log.i(TAG, "Speech recognition ended with " + error);
                stopRecognizer();
                if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) {
                    say("I can't make out speech without an internet connection.", false);
                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    say("Your phone's speech service isn't allowed to use the microphone.", false);
                } else {
                    finishTurn();  // nothing was said
                }
            }

            @Override
            public void onReadyForSpeech(Bundle params) {
            }

            @Override
            public void onBeginningOfSpeech() {
            }

            @Override
            public void onRmsChanged(float level) {
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
            }

            @Override
            public void onPartialResults(Bundle results) {
            }

            @Override
            public void onEvent(int type, Bundle params) {
            }
        });
        recognizer.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName()));
        main.postDelayed(() -> {
            if (current == turn && recognizer != null) finishTurn();  // the speech service never answered
        }, 30000);
    }

    private void ask(String text) {
        Kairo kairo = Kairo.get(this);
        if (!kairo.isSetUp()) {
            say("Open KAIRO and choose an AI service first.", false);
            return;
        }
        status("Thinking...");
        int current = ++turn;
        boolean asked = kairo.ask(text, reply -> {
            if (alive && current == turn) {
                say(reply, kairo.prefs.getBoolean("hands_free", false) || reply.trim().endsWith("?"));
            }
        });
        if (!asked) say("One moment, I'm still working on the last thing.", false);
    }

    /** Speaks, then either listens for a reply or goes back to waiting for the wake word. */
    private void say(String text, boolean thenListen) {
        if (!voiceReady) {
            finishTurn();
            return;
        }
        status("Speaking...");
        followUp = thenListen;
        String id = String.valueOf(++turn);
        int limit = TextToSpeech.getMaxSpeechInputLength() - 1;
        int result = voice.speak(text.length() > limit ? text.substring(0, limit) : text, TextToSpeech.QUEUE_FLUSH, null, id);
        if (result != TextToSpeech.SUCCESS) finishTurn();
    }

    private void spoken(String id) {
        if (!alive || !String.valueOf(turn).equals(id)) return;
        if (followUp) listenToRequest();
        else finishTurn();
    }

    private void finishTurn() {
        turn++;
        stopRecognizer();
        dropFocus();
        status("Say \"Hey Jarvis\"");
        synchronized (LOCK) {
            talking = false;
            LOCK.notifyAll();
        }
    }

    private void stopRecognizer() {
        if (recognizer != null) recognizer.destroy();
        recognizer = null;
    }

    private void dropFocus() {
        if (focus != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);
        focus = null;
    }
}

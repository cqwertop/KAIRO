package com.kairo.standalone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

/** The conversation screen. */
public class MainActivity extends Activity implements Kairo.Listener {
    static final String ACTION_SPEAK = "com.kairo.standalone.SPEAK";
    private static final int SPEECH_REQUEST = 41;

    private Kairo kairo;
    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private TextView status;
    private TextToSpeech voice;
    private boolean voiceReady, spokenQuestion, visible;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        kairo = Kairo.get(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(10), dp(12), dp(10));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(Ui.text(this, "KAIRO", 22, Ui.CYAN));
        status = Ui.text(this, "", 12, Ui.DIM);
        titles.addView(status);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        header.addView(Ui.button(this, "New", v -> confirmNew()));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gap.leftMargin = dp(8);
        header.addView(Ui.button(this, "Settings", v -> startActivity(new Intent(this, SettingsActivity.class))), gap);
        root.addView(header);

        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(12), dp(4), dp(12), dp(12));
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(messages);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(8), dp(12), dp(10));
        input = new EditText(this);
        input.setHint("Ask KAIRO anything...");
        input.setHintTextColor(Ui.DIM);
        input.setTextColor(Ui.TEXT);
        input.setMaxLines(4);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setBackground(Ui.rounded(this, Ui.PANEL, 14));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        bar.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(Ui.button(this, "Send", v -> sendTyped()), new LinearLayout.LayoutParams(gap));
        bar.addView(Ui.button(this, "Speak", v -> listen()), new LinearLayout.LayoutParams(gap));
        root.addView(bar);
        Ui.show(this, root);

        voice = new TextToSpeech(this, result -> {
            voiceReady = result == TextToSpeech.SUCCESS;
        });
        voice.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String id) {
            }

            @Override
            public void onDone(String id) {
                runOnUiThread(() -> {
                    if (visible && !kairo.isBusy() && "listen".equals(id) && kairo.prefs.getBoolean("hands_free", false)) listen();
                });
            }

            @Override
            public void onError(String id) {
            }
        });

        kairo.setListener(this);
        redraw();
        if (state == null) handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_SPEAK.equals(action) || Intent.ACTION_ASSIST.equals(action)) listen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = kairo.onScreen = true;
        WakeService.startIfOn(this);
        onBusy(kairo.isBusy());
    }

    @Override
    protected void onPause() {
        visible = kairo.onScreen = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        kairo.setListener(null);
        WakeService.setAppListening(false);
        voice.shutdown();
        super.onDestroy();
    }

    private int dp(float value) {
        return Ui.dp(this, value);
    }

    // ------------------------------------------------------------------ asking
    private boolean ready() {
        if (kairo.isSetUp()) return true;
        Toast.makeText(this, "Choose an AI service first.", Toast.LENGTH_LONG).show();
        startActivity(new Intent(this, SettingsActivity.class));
        return false;
    }

    private void sendTyped() {
        String text = input.getText().toString().trim();
        if (text.isEmpty() || kairo.isBusy() || !ready()) return;
        input.setText("");
        spokenQuestion = false;
        voice.stop();
        kairo.ask(text);
    }

    private void listen() {
        if (kairo.isBusy() || !ready()) return;
        voice.stop();
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "KAIRO is listening");
        try {
            WakeService.setAppListening(true);
            startActivityForResult(intent, SPEECH_REQUEST);
        } catch (ActivityNotFoundException e) {
            WakeService.setAppListening(false);
            Toast.makeText(this, "Speech recognition isn't available on this phone.", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SPEECH_REQUEST) WakeService.setAppListening(false);
        if (request != SPEECH_REQUEST || result != RESULT_OK || data == null) return;
        ArrayList<String> heard = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (heard == null || heard.isEmpty() || heard.get(0).trim().isEmpty()) return;
        spokenQuestion = true;
        kairo.ask(heard.get(0).trim());
    }

    // ------------------------------------------------------------------ showing
    @Override
    public void onMessage(String who, String text) {
        if (messages.getChildCount() > 0 && kairo.chat().length() <= 1) messages.removeAllViews();  // the welcome text
        addBubble(who, text);
        if ("kairo".equals(who) && !kairo.isSpeakingElsewhere() && voiceReady && kairo.prefs.getBoolean("speak", true)) {
            int limit = TextToSpeech.getMaxSpeechInputLength() - 1;
            voice.speak(text.length() > limit ? text.substring(0, limit) : text, TextToSpeech.QUEUE_FLUSH, null,
                    spokenQuestion ? "listen" : "reply");
        }
    }

    @Override
    public void onBusy(boolean busy) {
        status.setText(busy ? "Thinking..." : kairo.isSetUp()
                ? Providers.get(kairo.providerId()).label + " · " + kairo.model() : "Not set up yet");
    }

    private void redraw() {
        messages.removeAllViews();
        JSONArray chat = kairo.chat();
        for (int i = 0; i < chat.length(); i++) {
            JSONObject message = chat.optJSONObject(i);
            if (message != null) addBubble(J.str(message, "who"), J.str(message, "text"));
        }
        if (chat.length() == 0) {
            addBubble("kairo", kairo.isSetUp() ? "At your service. What do you need?"
                    : "Hello, I'm KAIRO. I run on this phone, no computer needed. Tap Settings to choose an AI service "
                    + "and add your key, then we can begin.");
        }
    }

    private void addBubble(String who, String text) {
        boolean mine = "you".equals(who), error = "error".equals(who);
        TextView bubble = Ui.text(this, text, 16, error ? Ui.ERROR : Ui.TEXT);
        bubble.setTextIsSelectable(true);
        bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
        bubble.setBackground(Ui.rounded(this, mine ? Ui.MINE : Ui.PANEL, 16));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = mine ? Gravity.END : Gravity.START;
        params.topMargin = dp(8);
        params.leftMargin = mine ? dp(48) : 0;
        params.rightMargin = mine ? 0 : dp(48);
        messages.addView(bubble, params);
        scroll.post(() -> scroll.scrollTo(0, messages.getBottom()));
    }

    private void confirmNew() {
        new AlertDialog.Builder(this).setTitle("Start a new conversation?")
                .setMessage("This clears the chat. Memories and tasks are kept.")
                .setPositiveButton("Start new", (dialog, which) -> {
                    voice.stop();
                    kairo.newConversation();
                    redraw();
                }).setNegativeButton("Cancel", null).show();
    }
}

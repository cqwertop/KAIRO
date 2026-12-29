package com.kairo.standalone;

import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;

/**
 * What KAIRO can do on the phone itself. Anything that would contact someone (calls, texts, emails, calendar events)
 * only opens the right app with the details filled in: the user always presses the final button.
 */
final class PhoneTools extends CoreTools {
    private final Context context;
    private long lastStart = -5001;

    PhoneTools(Context context, MemoryStore memory, TaskStore tasks) {
        super(memory, tasks);
        this.context = context.getApplicationContext();
    }

    @Override
    public JSONArray specs() {
        JSONArray specs = super.specs();
        specs.put(tool("open_app", "Open an app installed on this phone by name.", "name!", string("The app's name, e.g. \"Spotify\".")));
        specs.put(tool("open_website", "Open a web page in the browser.", "url!", string("The full address.")));
        specs.put(tool("search_web", "Show web search results on the phone's screen. You can't read the results.",
                "query!", string("What to search for.")));
        specs.put(tool("play_on_youtube", "Open a YouTube search for a video or song.", "query!", string("What to look for.")));
        specs.put(tool("navigate", "Open maps for a place or directions to it.", "place!", string("Place name or address.")));
        specs.put(tool("get_weather", "Current weather and a three day forecast for a town or city.",
                "city!", string("Town or city. Ask or recall if unknown.")));
        specs.put(tool("set_alarm", "Set an alarm in the phone's clock app (the next time that time comes round).",
                "hour!", integer("0-23."), "minute!", integer("0-59."), "label", string("Optional label.")));
        specs.put(tool("set_timer", "Start a countdown timer.", "seconds!", integer("Length in seconds."),
                "label", string("Optional label.")));
        specs.put(tool("dial_number", "Open the dialer with a number filled in. The user presses call.",
                "number!", string("Phone number.")));
        specs.put(tool("draft_text_message", "Open a text message with the words filled in. The user presses send.",
                "message!", string("The message."), "number", string("Phone number, if known.")));
        specs.put(tool("draft_email", "Open an email draft. The user presses send.", "subject!", string("Subject."),
                "body!", string("The whole email."), "to", string("Email address, if known.")));
        specs.put(tool("draft_calendar_event", "Open a new calendar event with the details filled in. The user saves it.",
                "title!", string("Event title."), "start!", string("\"YYYY-MM-DD HH:MM\" (24h)."),
                "minutes", integer("Length in minutes, default 60."), "location", string("Optional place.")));
        specs.put(tool("set_volume", "Set the media volume.", "percent!", integer("0-100.")));
        specs.put(tool("media_control", "Control whatever is playing.",
                "action!", choice("What to do.", "play_pause", "next", "previous")));
        specs.put(tool("flashlight", "Turn the flashlight on or off.", "on!", bool("true for on.")));
        specs.put(tool("get_battery", "The phone's battery level and whether it's charging."));
        specs.put(tool("copy_to_clipboard", "Copy text to the clipboard, for the user to paste.", "text!", string("The text.")));
        specs.put(tool("open_phone_settings", "Open a page of the phone's settings.", "page!",
                choice("Which page.", "main", "wifi", "bluetooth", "display", "sound", "battery", "apps", "location")));
        return specs;
    }

    @Override
    public String run(String name, JSONObject args) throws Exception {
        switch (name) {
            case "open_app":
                return openApp(J.str(args, "name"));
            case "open_website": {
                String url = J.str(args, "url").trim();
                if (!url.contains("://")) url = "https://" + url;
                String lower = url.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("https://") && !lower.startsWith("http://")) return "Only web addresses can be opened.";
                return start(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), "Opened " + url + ".");
            }
            case "search_web":
                return start(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q="
                        + Uri.encode(J.str(args, "query")))), "Search results are on screen.");
            case "play_on_youtube":
                return start(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query="
                        + Uri.encode(J.str(args, "query")))), "YouTube results are on screen; the user picks one.");
            case "navigate":
                return start(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(J.str(args, "place")))),
                        "Maps is open.");
            case "get_weather":
                return weather(J.str(args, "city"));
            case "set_alarm": {
                int hour = args.optInt("hour", -1), minute = args.optInt("minute", -1);
                if (hour < 0 || hour > 23 || minute < 0 || minute > 59) return "That isn't a valid time.";
                return start(new Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour)
                                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                                .putExtra(AlarmClock.EXTRA_MESSAGE, J.str(args, "label"))
                                .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
                        String.format(Locale.US, "Asked the clock app for an alarm at %02d:%02d.", hour, minute));
            }
            case "set_timer": {
                int seconds = args.optInt("seconds", 0);
                if (seconds < 1 || seconds > 86400) return "Timers can be from 1 second to 24 hours.";
                return start(new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                        .putExtra(AlarmClock.EXTRA_MESSAGE, J.str(args, "label"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Asked the clock app for a " + seconds + " second timer.");
            }
            case "dial_number":
                return start(new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", J.str(args, "number"), null)),
                        "The dialer is open. Nothing has been called yet.");
            case "draft_text_message":
                return start(new Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", J.str(args, "number"), null))
                        .putExtra("sms_body", J.str(args, "message")), "The draft is open. It hasn't been sent.");
            case "draft_email": {
                Intent email = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
                        .putExtra(Intent.EXTRA_SUBJECT, J.str(args, "subject")).putExtra(Intent.EXTRA_TEXT, J.str(args, "body"));
                if (!J.str(args, "to").isEmpty()) email.putExtra(Intent.EXTRA_EMAIL, new String[]{J.str(args, "to")});
                return start(email, "The draft is open. It hasn't been sent.");
            }
            case "draft_calendar_event": {
                LocalDateTime begin = TaskStore.parseDue(J.str(args, "start"));
                if (begin == null) return "The event needs a start time.";
                long from = begin.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
                return start(new Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                        .putExtra(CalendarContract.Events.TITLE, J.str(args, "title"))
                        .putExtra(CalendarContract.Events.EVENT_LOCATION, J.str(args, "location"))
                        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, from)
                        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, from + Math.max(1, args.optInt("minutes", 60)) * 60000L),
                        "The event is open. The user still has to save it.");
            }
            case "set_volume": {
                AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                int percent = Math.max(0, Math.min(100, args.optInt("percent", 50)));
                int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * percent / 100f), 0);
                return "Media volume is about " + percent + " percent.";
            }
            case "media_control": {
                String action = J.str(args, "action");
                int key = "next".equals(action) ? KeyEvent.KEYCODE_MEDIA_NEXT : "previous".equals(action)
                        ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
                return "Sent " + action + " to the media player.";
            }
            case "flashlight":
                return flashlight(args.optBoolean("on", true));
            case "get_battery": {
                BatteryManager battery = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                return battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) + " percent, "
                        + (battery.isCharging() ? "charging." : "not charging.");
            }
            case "copy_to_clipboard":
                ((ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE))
                        .setPrimaryClip(ClipData.newPlainText("KAIRO", J.str(args, "text")));
                return "Copied.";
            case "open_phone_settings":
                return start(new Intent(settingsAction(J.str(args, "page"))), "Settings are open.");
            default:
                return super.run(name, args);
        }
    }

    private String start(Intent intent, String done) {
        // Android silently ignores apps that open things from the background without this permission.
        if (!Kairo.get(context).onScreen && !Settings.canDrawOverlays(context)
                && SystemClock.elapsedRealtime() - lastStart > 5000) {
            return "Android blocked that because KAIRO isn't on screen. The user can allow it: KAIRO Settings, Hey Jarvis, "
                    + "\"Let KAIRO open things\".";
        }
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            lastStart = SystemClock.elapsedRealtime();
            boolean locked = ((KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE)).isKeyguardLocked();
            return locked ? done + " The phone is locked, so the user may need to unlock it to see it." : done;
        } catch (ActivityNotFoundException e) {
            return "No app on this phone can do that.";
        }
    }

    private static String simple(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private String openApp(String wanted) {
        String target = simple(wanted);
        if (target.isEmpty()) return "Which app?";
        List<ResolveInfo> apps = context.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        ResolveInfo best = null;
        int bestScore = 0;
        for (ResolveInfo app : apps) {
            String label = simple(String.valueOf(app.loadLabel(context.getPackageManager())));
            if (label.isEmpty()) continue;
            int score = label.equals(target) ? 4 : label.startsWith(target) ? 3 : label.contains(target) ? 2
                    : label.length() > 3 && target.contains(label) ? 1 : 0;
            if (score > bestScore) {
                best = app;
                bestScore = score;
            }
        }
        if (best == null) return "No app called " + wanted + " is installed.";
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(best.activityInfo.packageName);
        if (launch == null) return "That app can't be opened.";
        return start(launch, "Opened " + best.loadLabel(context.getPackageManager()) + ".");
    }

    private String flashlight(boolean on) throws Exception {
        CameraManager camera = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        for (String id : camera.getCameraIdList()) {
            if (Boolean.TRUE.equals(camera.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                camera.setTorchMode(id, on);
                return "Flashlight " + (on ? "on." : "off.");
            }
        }
        return "This phone has no flashlight.";
    }

    private static String settingsAction(String page) {
        switch (page) {
            case "wifi":
                return Settings.ACTION_WIFI_SETTINGS;
            case "bluetooth":
                return Settings.ACTION_BLUETOOTH_SETTINGS;
            case "display":
                return Settings.ACTION_DISPLAY_SETTINGS;
            case "sound":
                return Settings.ACTION_SOUND_SETTINGS;
            case "battery":
                return Intent.ACTION_POWER_USAGE_SUMMARY;
            case "apps":
                return Settings.ACTION_APPLICATION_SETTINGS;
            case "location":
                return Settings.ACTION_LOCATION_SOURCE_SETTINGS;
            default:
                return Settings.ACTION_SETTINGS;
        }
    }

    /** Open-Meteo: free, no key needed. */
    private String weather(String city) throws Exception {
        JSONArray places = Http.json("GET", "https://geocoding-api.open-meteo.com/v1/search?count=1&name=" + Uri.encode(city),
                null, null, 15000).optJSONArray("results");
        if (places == null || places.length() == 0) return "Couldn't find a place called " + city + ".";
        JSONObject place = places.optJSONObject(0);
        JSONObject data = Http.json("GET", "https://api.open-meteo.com/v1/forecast?latitude=" + J.str(place, "latitude")
                + "&longitude=" + J.str(place, "longitude") + "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
                + "&timezone=auto&forecast_days=3", null, null, 15000);
        return J.str(place, "name") + ", " + J.str(place, "country") + " (Celsius, km/h, WMO weather codes). Now: "
                + data.optJSONObject("current") + " Daily: " + data.optJSONObject("daily");
    }
}

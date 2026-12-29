package com.kairo.standalone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Choosing the AI service, its key and model, plus voice options and stored data. */
public class SettingsActivity extends Activity {
    private Kairo kairo;
    private final List<Providers.Provider> providers = new ArrayList<>(Providers.ALL.values());
    private Providers.Provider provider;
    private TextView blurb, result;
    private EditText key, address;
    private Button getKey, check;
    private Spinner models;
    private boolean checking;
    private Switch wake;
    private static final int WAKE_REQUEST = 42;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        kairo = Kairo.get(this);
        provider = Providers.get(kairo.providerId());
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 18);
        page.setPadding(pad, pad, pad, pad);

        page.addView(Ui.text(this, "Settings", 24, Ui.CYAN));
        heading(page, "AI service");
        Spinner chooser = new Spinner(this);
        List<String> labels = new ArrayList<>();
        for (Providers.Provider p : providers) labels.add(p.label);
        chooser.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        chooser.setSelection(providers.indexOf(provider));
        page.addView(chooser, Ui.wide(this, 4));
        blurb = Ui.text(this, "", 14, Ui.DIM);
        page.addView(blurb, Ui.wide(this, 4));
        address = field("Web address, e.g. http://192.168.1.20:11434/v1", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        page.addView(address, Ui.wide(this, 10));
        key = field("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        page.addView(key, Ui.wide(this, 10));
        getKey = Ui.button(this, "Get a key", v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(provider.keyUrl)));
            } catch (Exception e) {
                result.setText(provider.keyUrl);
            }
        });
        page.addView(getKey, Ui.wide(this, 10));
        check = Ui.button(this, "Check and save", v -> check());
        page.addView(check, Ui.wide(this, 10));
        result = Ui.text(this, "", 14, Ui.TEXT);
        page.addView(result, Ui.wide(this, 8));

        heading(page, "Model");
        models = new Spinner(this);
        page.addView(models, Ui.wide(this, 4));

        heading(page, "Voice");
        page.addView(toggle("Read answers aloud", "speak", true), Ui.wide(this, 4));
        page.addView(toggle("Hands-free: listen again after answering a spoken question", "hands_free", false), Ui.wide(this, 8));

        heading(page, "Hey Jarvis");
        page.addView(Ui.text(this, "Talk to KAIRO without opening it: say \"Hey Jarvis\", wait for the beep, then ask. The "
                + "phrase is spotted on this phone, and nothing is recorded until you say it. Uses extra battery.", 14, Ui.DIM),
                Ui.wide(this, 4));
        wake = toggle("Listen for \"Hey Jarvis\"", WakeService.SETTING, false);
        wake.setChecked(wake.isChecked() && WakeService.micAllowed(this));
        wake.setOnCheckedChangeListener((view, on) -> setWake(on));
        page.addView(wake, Ui.wide(this, 8));
        page.addView(toggle("Answer while the phone is locked (anyone nearby can ask)", "wake_locked", true), Ui.wide(this, 8));
        page.addView(Ui.button(this, "Let KAIRO open things", v -> openSystem(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)),
                Ui.wide(this, 10));
        page.addView(Ui.button(this, "Stop Android pausing it (battery)",
                v -> openSystem(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, false)), Ui.wide(this, 10));

        heading(page, "Your data");
        page.addView(Ui.text(this, "Memories, tasks and chats are stored only on this phone. What you say, and the "
                + "memories KAIRO knows, are sent to the AI service you chose so it can answer.", 14, Ui.DIM));
        page.addView(Ui.button(this, "See or delete memories", v -> showMemories()), Ui.wide(this, 10));
        page.addView(Ui.button(this, "Remove this service's key", v -> {
            kairo.vault.delete(provider.id);
            kairo.prefs.edit().remove("model_" + provider.id).apply();
            kairo.settingsChanged();
            showProvider();
            result.setText("Key removed from this phone.");
        }), Ui.wide(this, 10));
        page.addView(Ui.text(this, "Wake word models: openWakeWord by David Scripka, CC BY-NC-SA 4.0.", 12, Ui.DIM), Ui.wide(this, 16));
        page.addView(Ui.button(this, "Done", v -> finish()), Ui.wide(this, 24));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        Ui.show(this, scroll);

        chooser.setOnItemSelectedListener(new Picked() {
            @Override
            void picked(int position) {
                if (providers.get(position) == provider) return;
                provider = providers.get(position);
                result.setText("");
                // Only switch KAIRO over to services that are already set up; new ones switch once they're checked.
                if (!kairo.prefs.getString("model_" + provider.id, "").isEmpty()) {
                    kairo.prefs.edit().putString("provider", provider.id).apply();
                    kairo.settingsChanged();
                }
                showProvider();
            }
        });
        models.setOnItemSelectedListener(new Picked() {
            @Override
            void picked(int position) {
                String chosen = String.valueOf(models.getItemAtPosition(position));
                if (chosen.equals(kairo.prefs.getString("model_" + provider.id, ""))) return;
                kairo.prefs.edit().putString("model_" + provider.id, chosen).apply();
                kairo.settingsChanged();
            }
        });
        showProvider();
    }

    private abstract static class Picked implements AdapterView.OnItemSelectedListener {
        abstract void picked(int position);

        @Override
        public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            picked(position);
        }

        @Override
        public void onNothingSelected(AdapterView<?> parent) {
        }
    }

    private void heading(LinearLayout page, String text) {
        page.addView(Ui.text(this, text, 17, Ui.TEXT), Ui.wide(this, 24));
    }

    private EditText field(String hint, int type) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setHintTextColor(Ui.DIM);
        field.setTextColor(Ui.TEXT);
        field.setInputType(type);
        field.setBackground(Ui.rounded(this, Ui.PANEL, 12));
        int pad = Ui.dp(this, 14);
        field.setPadding(pad, pad, pad, pad);
        return field;
    }

    private Switch toggle(String label, String setting, boolean normal) {
        Switch toggle = new Switch(this);
        toggle.setText(label);
        toggle.setTextColor(Ui.TEXT);
        toggle.setTextSize(15);
        toggle.setChecked(kairo.prefs.getBoolean(setting, normal));
        toggle.setOnCheckedChangeListener((view, on) -> kairo.prefs.edit().putBoolean(setting, on).apply());
        return toggle;
    }

    // ------------------------------------------------------------------ Hey Jarvis
    private void setWake(boolean on) {
        if (!on) {
            kairo.prefs.edit().putBoolean(WakeService.SETTING, false).apply();
            WakeService.stop(this);
            return;
        }
        List<String> wanted = new ArrayList<>();
        wanted.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        requestPermissions(wanted.toArray(new String[0]), WAKE_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != WAKE_REQUEST) return;
        if (!WakeService.micAllowed(this)) {
            wake.setChecked(false);
            new AlertDialog.Builder(this).setMessage("KAIRO needs the microphone to hear \"Hey Jarvis\".")
                    .setPositiveButton("App settings", (dialog, which) -> openSystem(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true))
                    .setNegativeButton("Not now", null).show();
            return;
        }
        kairo.prefs.edit().putBoolean(WakeService.SETTING, true).apply();
        WakeService.startIfOn(this);
        if (!Settings.canDrawOverlays(this)) {
            new AlertDialog.Builder(this).setTitle("One more step")
                    .setMessage("To open apps, set alarms or start a text while KAIRO is closed, Android needs you to allow "
                            + "\"Display over other apps\" for KAIRO. Answers work without it.")
                    .setPositiveButton("Allow", (dialog, which) -> openSystem(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true))
                    .setNegativeButton("Skip", null).show();
        }
    }

    private void openSystem(String action, boolean forKairo) {
        Intent intent = new Intent(action);
        if (forKairo) intent.setData(Uri.fromParts("package", getPackageName(), null));
        try {
            startActivity(intent);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void showProvider() {
        boolean custom = "custom".equals(provider.id);
        blurb.setText(provider.blurb);
        address.setVisibility(custom ? View.VISIBLE : View.GONE);
        address.setText(kairo.prefs.getString("base_url_" + provider.id, ""));
        getKey.setVisibility(provider.keyUrl.isEmpty() ? View.GONE : View.VISIBLE);
        key.setText("");
        key.setHint(!kairo.vault.load(provider.id).isEmpty() ? "Key saved (paste a new one to replace it)"
                : custom ? "API key (leave empty if it doesn't need one)" : "Paste your API key");
        String saved = kairo.prefs.getString("model_" + provider.id, "");
        showModels(saved.isEmpty() ? Collections.emptyList() : Collections.singletonList(saved), saved);
    }

    private void showModels(List<String> names, String selected) {
        models.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        if (names.contains(selected)) models.setSelection(names.indexOf(selected));
    }

    private void check() {
        if (checking) return;
        Providers.Provider checked = provider;
        String typed = key.getText().toString().trim();
        String secret = typed.isEmpty() ? kairo.vault.load(checked.id) : typed;
        boolean custom = "custom".equals(checked.id);
        String url = custom ? address.getText().toString().trim() : checked.baseUrl;
        if (secret.isEmpty() && !custom) {
            result.setText("Paste your API key first.");
            return;
        }
        if (custom && !url.startsWith("http://") && !url.startsWith("https://")) {
            result.setText("The web address must start with http:// or https://.");
            return;
        }
        checking = true;
        check.setEnabled(false);
        result.setText("Checking...");
        new Thread(() -> {
            List<String> found = null;
            String problem = null;
            try {
                found = Providers.listModels(checked, url, secret);
                if (found.isEmpty()) problem = "That worked, but the service offers no chat models for this key.";
                else if (!typed.isEmpty()) kairo.vault.save(checked.id, typed);
            } catch (Exception e) {
                problem = e.getMessage() == null ? "Couldn't save the key on this phone." : e.getMessage();
            }
            List<String> names = found;
            String error = problem;
            runOnUiThread(() -> {
                checking = false;
                check.setEnabled(true);
                if (provider != checked) return;  // a different service was picked meanwhile
                if (error != null) {
                    result.setText(error);
                    return;
                }
                String current = kairo.prefs.getString("model_" + checked.id, "");
                String chosen = names.contains(current) ? current : Providers.suggestModel(checked, names);
                kairo.prefs.edit().putString("provider", checked.id).putString("model_" + checked.id, chosen)
                        .putString("base_url_" + checked.id, custom ? url : "").apply();
                kairo.settingsChanged();
                key.setText("");
                key.setHint("Key saved (paste a new one to replace it)");
                showModels(names, chosen);
                result.setText("Working. KAIRO is using " + chosen + ".");
            });
        }).start();
    }

    private void showMemories() {
        List<JSONObject> items = kairo.memory.all("");
        if (items.isEmpty()) {
            new AlertDialog.Builder(this).setMessage("KAIRO hasn't stored any memories yet.").setPositiveButton("OK", null).show();
            return;
        }
        String[] lines = new String[items.size()];
        boolean[] ticked = new boolean[items.size()];
        for (int i = 0; i < lines.length; i++) lines[i] = J.str(items.get(i), "text");
        new AlertDialog.Builder(this).setTitle("Tick any to delete")
                .setMultiChoiceItems(lines, ticked, (dialog, which, on) -> ticked[which] = on)
                .setPositiveButton("Delete ticked", (dialog, which) -> {
                    List<Integer> ids = new ArrayList<>();
                    for (int i = 0; i < ticked.length; i++) if (ticked[i]) ids.add(items.get(i).optInt("id"));
                    kairo.memory.delete(ids);
                }).setNegativeButton("Close", null).show();
    }
}

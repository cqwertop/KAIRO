package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Online AI services KAIRO can use with an API key. Mirrors providers.py in the desktop app.
 *
 * Anthropic (Claude) has its own API. Most other companies offer an "OpenAI-compatible" API, so one client covers
 * all of them. Model names change often, so they aren't hard-coded: after the key is checked, KAIRO asks the
 * service which models the key can use and suggests one.
 */
final class Providers {
    private Providers() {
    }

    static final String ANTHROPIC_VERSION = "2023-06-01";

    static final class Provider {
        final String id, label, kind, baseUrl, keyPrefix, keyUrl, blurb;
        final String[] prefer;

        Provider(String id, String label, String kind, String baseUrl, String keyPrefix, String keyUrl, String blurb,
                 String... prefer) {
            this.id = id;
            this.label = label;
            this.kind = kind;
            this.baseUrl = baseUrl;
            this.keyPrefix = keyPrefix;
            this.keyUrl = keyUrl;
            this.blurb = blurb;
            this.prefer = prefer;
        }

        boolean isAnthropic() {
            return "anthropic".equals(kind);
        }
    }

    static final Map<String, Provider> ALL = new LinkedHashMap<>();

    private static void add(Provider provider) {
        ALL.put(provider.id, provider);
    }

    static {
        add(new Provider("anthropic", "Anthropic Claude", "anthropic", "https://api.anthropic.com", "sk-ant-",
                "https://console.anthropic.com/settings/keys",
                "Claude - very capable at conversation and using tools. Can search the web. Pay per use.",
                "sonnet", "haiku", "opus"));
        add(new Provider("openai", "OpenAI", "openai", "https://api.openai.com/v1", "sk-",
                "https://platform.openai.com/api-keys",
                "The company behind ChatGPT. Pay per use - separate from a ChatGPT Plus subscription.",
                "gpt-5-mini", "gpt-5", "gpt-4.1-mini", "gpt-4.1", "gpt-4o-mini", "gpt-4o"));
        add(new Provider("gemini", "Google Gemini", "openai",
                "https://generativelanguage.googleapis.com/v1beta/openai", "AIza",
                "https://aistudio.google.com/apikey", "Google's AI. Has a free tier with daily limits.",
                "gemini-2.5-flash", "gemini-flash-latest", "flash", "gemini-2.5-pro", "pro"));
        add(new Provider("openrouter", "OpenRouter", "openai", "https://openrouter.ai/api/v1", "sk-or-",
                "https://openrouter.ai/keys", "One key for models from many companies. Some models are free.",
                "openai/gpt-5-mini", "anthropic/claude", "google/gemini", "openai/"));
        add(new Provider("groq", "Groq", "openai", "https://api.groq.com/openai/v1", "gsk_",
                "https://console.groq.com/keys", "Very fast answers from open models. Has a free tier.",
                "llama-3.3-70b", "llama", "qwen", "gpt-oss"));
        add(new Provider("mistral", "Mistral AI", "openai", "https://api.mistral.ai/v1", "",
                "https://console.mistral.ai/api-keys", "European AI company. Pay per use, with a free experiment tier.",
                "mistral-medium-latest", "mistral-small-latest", "mistral-large-latest"));
        add(new Provider("deepseek", "DeepSeek", "openai", "https://api.deepseek.com/v1", "sk-",
                "https://platform.deepseek.com/api_keys", "Low-cost models. Pay per use.", "deepseek-chat"));
        add(new Provider("xai", "xAI Grok", "openai", "https://api.x.ai/v1", "xai-", "https://console.x.ai",
                "Grok models. Pay per use.", "grok-4", "grok-3", "grok"));
        add(new Provider("custom", "Another service", "openai", "", "", "",
                "Any service with an OpenAI-compatible API, including Ollama on your own computer "
                        + "(http://<its address>:11434/v1). You'll need its web address (base URL)."));
    }

    static Provider get(String id) {
        Provider provider = ALL.get(id);
        return provider != null ? provider : ALL.get("anthropic");
    }

    /** Models that can't hold a conversation (images, audio, embeddings...). Hidden from the model list. */
    private static final Pattern NOT_CHAT = Pattern.compile(
            "embed|whisper|tts|dall-e|image|audio|moderation|realtime|transcribe|search|vision-preview|davinci|"
                    + "babbage|computer-use|guard|aqa|imagen|veo|speech", Pattern.CASE_INSENSITIVE);

    /** A problem talking to a provider; the message is written for the user. */
    static final class ProviderError extends Exception {
        ProviderError(String message) {
            super(message);
        }
    }

    static String explainHttpError(int code, String body, String label) {
        String text = body == null ? "" : body.toLowerCase();
        if ((code == 401 || code == 403) && (text.contains("key") || text.contains("auth") || code == 401)) {
            return label + " didn't accept this key. Copy the whole key again, with no spaces, and check it hasn't "
                    + "been deleted.";
        }
        if (code == 402 || text.contains("billing") || text.contains("credit") || text.contains("quota")) {
            return "The key works, but the " + label + " account has no credit or has run out of quota. Check billing.";
        }
        if (code == 429) return label + " says there have been too many requests. Wait a minute and try again.";
        if (code == 404) return "That address or model wasn't found. Check the service's web address and the model name.";
        if (code >= 500) return label + " is having problems right now. Try again in a few minutes.";
        return label + " returned an error (" + code + "): " + shortError(body);
    }

    static String shortError(String body) {
        String message = "";
        JSONObject parsed = J.parse(body);
        JSONObject error = parsed.optJSONObject("error");
        if (error != null) message = J.str(error, "message");
        if (message.isEmpty()) message = J.str(parsed, "message");
        if (message.isEmpty()) message = body == null ? "" : body.trim();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    static Map<String, String> headers(Provider provider, String key) {
        Map<String, String> headers = new HashMap<>();
        if (provider.isAnthropic()) {
            headers.put("x-api-key", key);
            headers.put("anthropic-version", ANTHROPIC_VERSION);
        } else if (key != null && !key.isEmpty()) {
            headers.put("Authorization", "Bearer " + key);
        }
        return headers;
    }

    /** Check the key (listing models is free) and return the chat models it can use. */
    static List<String> listModels(Provider provider, String baseUrl, String key) throws ProviderError {
        String base = trimSlash(baseUrl);
        String url = provider.isAnthropic() ? base + "/v1/models?limit=100" : base + "/models";
        JSONObject data;
        try {
            data = Http.json("GET", url, headers(provider, key), null, 20000);
        } catch (Http.HttpError e) {
            throw new ProviderError(explainHttpError(e.code, e.body, provider.label));
        } catch (IOException e) {
            throw new ProviderError("Couldn't reach " + provider.label + ". Check your internet connection"
                    + ("custom".equals(provider.id) ? " and the web address." : "."));
        }
        JSONArray items = data.optJSONArray("data");
        if (items == null) items = data.optJSONArray("models");
        List<String> ids = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            String id = item == null ? "" : J.str(item, "id");
            if (id.isEmpty() && item != null) id = J.str(item, "name");
            if (id.startsWith("models/")) id = id.substring("models/".length());
            if (!id.isEmpty() && !NOT_CHAT.matcher(id).find() && !ids.contains(id)) ids.add(id);
        }
        // Anthropic lists its newest models first, which is the order worth keeping.
        if (!provider.isAnthropic()) Collections.sort(ids);
        return ids;
    }

    static String suggestModel(Provider provider, List<String> models) {
        for (String wanted : provider.prefer) {
            for (String model : models) if (model.equals(wanted)) return model;
            String best = null;
            for (String model : models) {
                if (!model.contains(wanted)) continue;
                if (provider.isAnthropic()) return model;  // newest first
                if (best == null || model.length() < best.length()) best = model;
            }
            if (best != null) return best;
        }
        return models.isEmpty() ? "" : models.get(0);
    }

    static String trimSlash(String url) {
        String trimmed = url == null ? "" : url.trim();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        return trimmed;
    }
}

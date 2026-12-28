package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The AI side of KAIRO on the phone: sends the conversation to the chosen service and runs the tools it asks for
 * until it has an answer. Talks to Anthropic's API directly, and to every other service through the
 * OpenAI-compatible chat API (switching to OpenAI's newer Responses API for models that need it for tools).
 *
 * Blocking: call ask() from a background thread. Mirrors brains.py in the desktop app.
 */
final class Brain {
    static final int MAX_STEPS = 12;
    static final int MAX_HISTORY = 40;
    static final String NO_TOOLS_NOTE = "Heads up: the AI model I'm set to use can't use tools, so I can't open apps "
            + "or do things on this phone. Choose a different model in Settings to fix that.";
    private static final String TOO_MANY_STEPS = "That took more steps than I can manage.";

    /** Something went wrong; the message is written for the user. */
    static final class BrainError extends Exception {
        BrainError(String message) {
            super(message);
        }
    }

    interface Prompt {
        String get();
    }

    private final Providers.Provider provider;
    private final String baseUrl, key, model;
    private final Prompt prompt;
    private final ToolBox tools;
    private List<JSONObject> history = new ArrayList<>();
    private boolean useTools = true;
    private boolean webSearch = true;      // Anthropic's built-in web search
    private boolean responses = false;     // true once OpenAI says this model needs /responses for tools
    private boolean warnNoTools = false;
    int timeoutMs = 120000;

    Brain(Providers.Provider provider, String baseUrl, String key, String model, Prompt prompt, ToolBox tools) {
        this.provider = provider;
        this.baseUrl = Providers.trimSlash(baseUrl == null || baseUrl.trim().isEmpty() ? provider.baseUrl : baseUrl);
        this.key = key == null ? "" : key.trim();
        this.model = model == null ? "" : model.trim();
        this.prompt = prompt;
        this.tools = tools;
    }

    String name() {
        return provider.label + " (" + model + ")";
    }

    /** Identifies the service and message format, so saved history is only reused where it still fits. */
    String historyKind() {
        return provider.kind + "|" + provider.id;
    }

    synchronized JSONArray exportHistory() {
        return new JSONArray(history);
    }

    synchronized void importHistory(JSONArray saved) {
        history = new ArrayList<>();
        for (int i = 0; saved != null && i < saved.length(); i++) {
            JSONObject message = saved.optJSONObject(i);
            if (message != null) history.add(message);
        }
        trim();
    }

    synchronized void reset() {
        history = new ArrayList<>();
    }

    synchronized String ask(String text) throws BrainError {
        if (model.isEmpty()) throw new BrainError("No AI model is chosen yet. Open Settings and pick one.");
        if (baseUrl.isEmpty()) throw new BrainError("The AI service has no web address. Open Settings and add it.");
        List<JSONObject> before = new ArrayList<>(history);
        history.add(J.obj("role", "user", "content", text));
        try {
            String reply;
            if (provider.isAnthropic()) {
                reply = askAnthropic();
            } else {
                try {
                    reply = responses ? askResponses() : askChat();
                } catch (UseResponsesApi e) {
                    responses = true;
                    history = new ArrayList<>(before);
                    history.add(J.obj("role", "user", "content", text));
                    reply = askResponses();
                }
            }
            trim();
            reply = stripThink(reply);
            if (warnNoTools) {
                warnNoTools = false;
                reply = (NO_TOOLS_NOTE + " " + reply).trim();
            }
            return reply.isEmpty() ? "Sorry, I didn't get a response." : reply;
        } catch (Refused e) {
            history = before;
            return "I'm afraid I can't help with that one.";
        } catch (Http.HttpError e) {
            history = before;
            throw new BrainError(Providers.explainHttpError(e.code, e.body, provider.label));
        } catch (IOException e) {
            history = before;
            throw new BrainError("Couldn't reach " + provider.label + ". Check your internet connection.");
        } catch (RuntimeException e) {
            history = before;
            throw new BrainError("Something went wrong talking to " + provider.label + ": " + e.getMessage());
        }
    }

    private String system() {
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, h:mm a", Locale.US));
        return prompt.get() + "\n\nCurrent local time: " + now + ".";
    }

    private String runTool(String name, JSONObject args) {
        String result;
        try {
            result = tools.run(name, args == null ? new JSONObject() : args);
        } catch (Exception e) {
            result = "Error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        if (result == null || result.isEmpty()) result = "Done.";
        return result.length() > 6000 ? result.substring(0, 6000) + "..." : result;
    }

    // ------------------------------------------------------------------ Anthropic (Claude)
    private static final class Refused extends RuntimeException {
    }

    private String askAnthropic() throws IOException {
        for (int step = 0; step < MAX_STEPS; step++) {
            JSONObject payload = J.obj("model", model, "max_tokens", 2000, "system", system(),
                    "messages", new JSONArray(history));
            JSONArray specs = new JSONArray();
            if (useTools) {
                JSONArray all = tools.specs();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject spec = all.optJSONObject(i);
                    specs.put(J.obj("name", J.str(spec, "name"), "description", J.str(spec, "description"),
                            "input_schema", spec.optJSONObject("parameters")));
                }
            }
            if (webSearch) specs.put(J.obj("type", "web_search_20250305", "name", "web_search", "max_uses", 3));
            if (specs.length() > 0) put(payload, "tools", specs);

            JSONObject data;
            try {
                data = Http.json("POST", baseUrl + "/v1/messages", Providers.headers(provider, key), payload, timeoutMs);
            } catch (Http.HttpError e) {
                if (e.code == 400 && webSearch && e.body.toLowerCase(Locale.ROOT).contains("web_search")) {
                    webSearch = false;  // this account or model can't use web search; carry on without it
                    step--;
                    continue;
                }
                throw e;
            }
            String stop = J.str(data, "stop_reason");
            if ("refusal".equals(stop)) throw new Refused();
            JSONArray content = data.optJSONArray("content");
            if (content == null || content.length() == 0) content = J.arr(J.obj("type", "text", "text", "(no reply)"));
            history.add(J.obj("role", "assistant", "content", content));
            if ("pause_turn".equals(stop)) continue;  // a long web search: ask Claude to carry on

            JSONArray results = new JSONArray();
            StringBuilder reply = new StringBuilder();
            for (int i = 0; i < content.length(); i++) {
                JSONObject block = content.optJSONObject(i);
                if (block == null) continue;
                String type = J.str(block, "type");
                if ("text".equals(type)) {
                    reply.append(J.str(block, "text"));
                } else if ("tool_use".equals(type)) {
                    results.put(J.obj("type", "tool_result", "tool_use_id", J.str(block, "id"),
                            "content", runTool(J.str(block, "name"), block.optJSONObject("input"))));
                }
            }
            if (results.length() == 0) return "(no reply)".contentEquals(reply) ? "" : reply.toString().trim();
            history.add(J.obj("role", "user", "content", results));
        }
        return TOO_MANY_STEPS;
    }

    // ------------------------------------------------------------------ OpenAI-compatible services
    /** OpenAI said this model only supports tools through its newer /responses API. */
    private static final class UseResponsesApi extends RuntimeException {
    }

    /** True only when an error says the model can't use tools at all (not e.g. a problem with one tool). */
    static boolean toolsUnsupported(String body) {
        String text = body == null ? "" : body.toLowerCase(Locale.ROOT);
        if (!text.contains("tool") && !text.contains("function")) return false;
        for (String phrase : new String[]{"not support", "unsupported", "does not support", "no endpoints found",
                "not available", "not enabled"}) {
            if (text.contains(phrase)) return true;
        }
        return false;
    }

    /** Handles a refused request that had tools. True = tools are now off, so try again without them. */
    private boolean toolsFailed(Http.HttpError e) {
        if (!useTools || (e.code != 400 && e.code != 404 && e.code != 422)) return false;
        if (e.code == 400 && e.body.contains("/responses") && !responses) throw new UseResponsesApi();
        if (toolsUnsupported(e.body)) {
            useTools = false;
            warnNoTools = true;
            return true;
        }
        return false;
    }

    private JSONArray functionSpecs(boolean flat) {
        JSONArray specs = new JSONArray();
        JSONArray all = tools.specs();
        for (int i = 0; i < all.length(); i++) {
            JSONObject spec = all.optJSONObject(i);
            if (flat) {
                specs.put(J.obj("type", "function", "name", J.str(spec, "name"),
                        "description", J.str(spec, "description"), "parameters", spec.optJSONObject("parameters")));
            } else {
                specs.put(J.obj("type", "function", "function", spec));
            }
        }
        return specs;
    }

    /** A chat message's text, whether the service sent a plain string or a list of parts. */
    private static String contentText(JSONObject message) {
        JSONArray parts = message.optJSONArray("content");
        if (parts == null) return J.str(message, "content");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part != null) text.append(J.str(part, "text"));
        }
        return text.toString();
    }

    private String askChat() throws IOException {
        for (int step = 0; step < MAX_STEPS; step++) {
            JSONArray messages = new JSONArray();
            messages.put(J.obj("role", "system", "content", system()));
            for (JSONObject message : history) messages.put(message);
            JSONObject payload = J.obj("model", model, "messages", messages);
            if (useTools) put(payload, "tools", functionSpecs(false));

            JSONObject data;
            try {
                data = Http.json("POST", baseUrl + "/chat/completions", Providers.headers(provider, key), payload, timeoutMs);
            } catch (Http.HttpError e) {
                if (toolsFailed(e)) {
                    step--;
                    continue;
                }
                throw e;
            }
            JSONArray choices = data.optJSONArray("choices");
            JSONObject message = choices == null || choices.length() == 0 ? null : choices.optJSONObject(0).optJSONObject("message");
            if (message == null) throw new IOException("No answer in the reply.");
            String text = contentText(message);
            JSONArray calls = message.optJSONArray("tool_calls");
            JSONObject entry = J.obj("role", "assistant", "content", text);
            if (calls != null && calls.length() > 0) put(entry, "tool_calls", calls);
            history.add(entry);
            if (calls == null || calls.length() == 0) return text;
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                JSONObject function = call == null ? null : call.optJSONObject("function");
                String name = function == null ? "" : J.str(function, "name");
                String id = call == null ? "" : J.str(call, "id");
                history.add(J.obj("role", "tool", "tool_call_id", id.isEmpty() ? name : id,
                        "content", runTool(name, arguments(function))));
            }
        }
        return TOO_MANY_STEPS;
    }

    /** Tool arguments arrive as JSON text from most services, and as an object from a few. */
    private static JSONObject arguments(JSONObject holder) {
        if (holder == null) return new JSONObject();
        JSONObject direct = holder.optJSONObject("arguments");
        return direct != null ? direct : J.parse(J.str(holder, "arguments"));
    }

    /**
     * OpenAI's /responses API. Tool results go back with previous_response_id, so the model's own reasoning stays
     * on OpenAI's side between steps.
     */
    private String askResponses() throws IOException {
        JSONArray convo = new JSONArray();
        for (JSONObject message : history) {
            String role = J.str(message, "role");
            String content = J.str(message, "content");
            if (("user".equals(role) || "assistant".equals(role)) && !content.isEmpty() && !message.has("tool_calls")) {
                convo.put(J.obj("role", role, "content", content));
            }
        }
        JSONObject payload = J.obj("model", model, "instructions", system(), "input", convo);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (useTools) put(payload, "tools", functionSpecs(true));
            else payload.remove("tools");
            JSONObject data;
            try {
                data = Http.json("POST", baseUrl + "/responses", Providers.headers(provider, key), payload, timeoutMs);
            } catch (Http.HttpError e) {
                if (toolsFailed(e)) {
                    step--;
                    continue;
                }
                throw e;
            }
            JSONArray output = data.optJSONArray("output");
            JSONArray results = new JSONArray();
            StringBuilder reply = new StringBuilder();
            for (int i = 0; output != null && i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                if (item == null) continue;
                String type = J.str(item, "type");
                if ("function_call".equals(type)) {
                    results.put(J.obj("type", "function_call_output", "call_id", J.str(item, "call_id"),
                            "output", runTool(J.str(item, "name"), arguments(item))));
                } else if ("message".equals(type)) {
                    JSONArray parts = item.optJSONArray("content");
                    for (int p = 0; parts != null && p < parts.length(); p++) {
                        JSONObject part = parts.optJSONObject(p);
                        if (part != null && "output_text".equals(J.str(part, "type"))) reply.append(J.str(part, "text"));
                    }
                }
            }
            if (results.length() == 0) {
                history.add(J.obj("role", "assistant", "content", reply.toString()));
                return reply.toString();
            }
            payload = J.obj("model", model, "instructions", system(), "previous_response_id", J.str(data, "id"),
                    "input", results);
        }
        return TOO_MANY_STEPS;
    }

    // ------------------------------------------------------------------ helpers
    /** Keeps the history short, always starting on a plain user message (never a tool result). */
    private void trim() {
        if (history.size() <= MAX_HISTORY) return;
        int cut = history.size() - MAX_HISTORY;
        while (cut < history.size()) {
            JSONObject message = history.get(cut);
            if ("user".equals(J.str(message, "role")) && message.opt("content") instanceof String) break;
            cut++;
        }
        history = new ArrayList<>(history.subList(cut, history.size()));
    }

    static String stripThink(String text) {
        return text == null ? "" : text.replaceAll("(?s)<think>.*?</think>", "").trim();
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}

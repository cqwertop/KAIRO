package com.kairo.standalone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** Tests for the parts of KAIRO that don't need a phone: the AI conversation loop, providers, memory and tasks. */
public class CoreTest {
    /** A stand-in AI service: answers each request with the next queued reply and records what it was sent. */
    private ServerSocket server;
    private String base;
    private final Deque<Object[]> replies = new ArrayDeque<>();   // {status, body}
    private final List<JSONObject> requests = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final List<String> auth = new ArrayList<>();
    private File folder;
    private MemoryStore memory;
    private TaskStore tasks;

    @Before
    public void setUp() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    handle(socket);
                } catch (Exception ignored) {
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        base = "http://127.0.0.1:" + server.getLocalPort();
        folder = Files.createTempDirectory("kairo-test").toFile();
        memory = new MemoryStore(new File(folder, "memory.json"));
        tasks = new TaskStore(new File(folder, "tasks.json"));
    }

    @After
    public void tearDown() throws Exception {
        server.close();
    }

    private void handle(Socket socket) throws Exception {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!new String(head.toByteArray(), StandardCharsets.UTF_8).endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) return;
            head.write(next);
        }
        String[] lines = new String(head.toByteArray(), StandardCharsets.UTF_8).split("\r\n");
        int length = 0;
        String credentials = "";
        for (String line : lines) {
            String lower = line.toLowerCase();
            if (lower.startsWith("content-length:")) length = Integer.parseInt(line.substring(15).trim());
            if (lower.startsWith("x-api-key:")) credentials = "x-api-key " + line.substring(10).trim();
            if (lower.startsWith("authorization:")) credentials = line.substring(14).trim();
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) read += in.read(body, read, length - read);
        requests.add(length == 0 ? new JSONObject() : new JSONObject(new String(body, StandardCharsets.UTF_8)));
        paths.add(lines[0].split(" ")[1]);
        auth.add(credentials);
        Object[] reply = replies.isEmpty() ? new Object[]{500, "{}"} : replies.poll();
        byte[] out = String.valueOf(reply[1]).getBytes(StandardCharsets.UTF_8);
        socket.getOutputStream().write(("HTTP/1.1 " + reply[0] + " Reply\r\nContent-Type: application/json\r\nContent-Length: "
                + out.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().write(out);
        socket.getOutputStream().flush();
    }

    private void reply(int status, String body) {
        replies.add(new Object[]{status, body.replace('\'', '"')});
    }

    private Brain brain(String providerId) {
        Providers.Provider provider = Providers.get(providerId);
        String url = provider.isAnthropic() ? base : base + "/v1";
        return new Brain(provider, url, "test-key", "test-model", () -> "You are KAIRO.", new CoreTools(memory, tasks));
    }

    // ------------------------------------------------------------------ Anthropic
    @Test
    public void claudeRunsToolsUntilItHasAnAnswer() throws Exception {
        reply(200, "{'stop_reason':'tool_use','content':[{'type':'text','text':'One moment.'},"
                + "{'type':'tool_use','id':'tu_1','name':'remember','input':{'text':'The user has a dog called Rex.','category':'fact'}}]}");
        reply(200, "{'stop_reason':'end_turn','content':[{'type':'text','text':'Noted, '},{'type':'text','text':'Rex it is.'}]}");
        Brain brain = brain("anthropic");

        assertEquals("Noted, Rex it is.", brain.ask("Remember my dog is called Rex"));

        assertEquals("/v1/messages", paths.get(0));
        assertEquals("x-api-key test-key", auth.get(0));
        JSONObject first = requests.get(0);
        assertEquals("test-model", first.optString("model"));
        assertTrue(first.optString("system").startsWith("You are KAIRO."));
        assertTrue(first.optString("system").contains("Current local time"));
        JSONArray sentTools = first.optJSONArray("tools");
        assertEquals("remember", sentTools.optJSONObject(0).optString("name"));
        assertNotNull(sentTools.optJSONObject(0).optJSONObject("input_schema"));
        assertEquals("web_search", sentTools.optJSONObject(sentTools.length() - 1).optString("name"));

        JSONArray messages = requests.get(1).optJSONArray("messages");
        assertEquals(3, messages.length());
        JSONObject result = messages.optJSONObject(2).optJSONArray("content").optJSONObject(0);
        assertEquals("tool_result", result.optString("type"));
        assertEquals("tu_1", result.optString("tool_use_id"));
        assertTrue(result.optString("content").startsWith("Remembered #1"));
        assertEquals(1, memory.size());
        assertEquals(4, brain.exportHistory().length());
    }

    @Test
    public void claudeCarriesOnWithoutWebSearchWhenItIsRefused() throws Exception {
        reply(400, "{'error':{'message':'tools.7: web_search_20250305 is not available for this model'}}");
        reply(200, "{'stop_reason':'end_turn','content':[{'type':'text','text':'Hello.'}]}");
        Brain brain = brain("anthropic");

        assertEquals("Hello.", brain.ask("Hi"));

        JSONArray retried = requests.get(1).optJSONArray("tools");
        for (int i = 0; i < retried.length(); i++) assertFalse("web_search".equals(retried.optJSONObject(i).optString("name")));
    }

    @Test
    public void claudeRefusalLeavesNoTraceInTheConversation() throws Exception {
        reply(200, "{'stop_reason':'refusal','content':[]}");
        Brain brain = brain("anthropic");
        assertEquals("I'm afraid I can't help with that one.", brain.ask("Something"));
        assertEquals(0, brain.exportHistory().length());
    }

    // ------------------------------------------------------------------ OpenAI-compatible
    @Test
    public void openAiStyleServicesRunToolsToo() throws Exception {
        reply(200, "{'choices':[{'message':{'role':'assistant','content':null,'tool_calls':[{'id':'call_1','type':'function',"
                + "'function':{'name':'add_task','arguments':'{\\'title\\':\\'Maths worksheet\\',\\'due\\':\\'2031-05-02\\'}'}}]}}]}");
        reply(200, "{'choices':[{'message':{'role':'assistant','content':'<think>hmm</think>Added it.'}}]}");
        Brain brain = brain("openai");

        assertEquals("Added it.", brain.ask("Add my maths worksheet for the second of May"));

        assertEquals("/v1/chat/completions", paths.get(0));
        assertEquals("Bearer test-key", auth.get(0));
        JSONObject first = requests.get(0);
        assertEquals("system", first.optJSONArray("messages").optJSONObject(0).optString("role"));
        assertEquals("function", first.optJSONArray("tools").optJSONObject(0).optString("type"));
        assertEquals("remember", first.optJSONArray("tools").optJSONObject(0).optJSONObject("function").optString("name"));

        JSONArray messages = requests.get(1).optJSONArray("messages");
        JSONObject assistant = messages.optJSONObject(2);
        assertEquals("", assistant.optString("content"));   // a JSON null must not become the text "null"
        assertEquals("call_1", assistant.optJSONArray("tool_calls").optJSONObject(0).optString("id"));
        JSONObject toolMessage = messages.optJSONObject(3);
        assertEquals("tool", toolMessage.optString("role"));
        assertEquals("call_1", toolMessage.optString("tool_call_id"));
        assertTrue(toolMessage.optString("content").startsWith("Added #1 Maths worksheet"));
        assertEquals(1, tasks.openCount());
    }

    @Test
    public void switchesToTheResponsesApiWhenOpenAiAsksForIt() throws Exception {
        reply(400, "{'error':{'message':'This model only supports tools via /v1/responses.'}}");
        reply(200, "{'id':'resp_1','output':[{'type':'reasoning'},{'type':'function_call','call_id':'c1','name':'recall','arguments':'{}'}]}");
        reply(200, "{'id':'resp_2','output':[{'type':'message','content':[{'type':'output_text','text':'Nothing yet.'}]}]}");
        reply(200, "{'id':'resp_3','output':[{'type':'message','content':[{'type':'output_text','text':'Still here.'}]}]}");
        Brain brain = brain("openai");

        assertEquals("Nothing yet.", brain.ask("What do you remember?"));

        assertEquals(Arrays.asList("/v1/chat/completions", "/v1/responses", "/v1/responses"), paths);
        JSONObject first = requests.get(1);
        assertEquals("recall", first.optJSONArray("tools").optJSONObject(0 + 1).optString("name"));
        assertEquals("What do you remember?", first.optJSONArray("input").optJSONObject(0).optString("content"));
        JSONObject second = requests.get(2);
        assertEquals("resp_1", second.optString("previous_response_id"));
        JSONObject output = second.optJSONArray("input").optJSONObject(0);
        assertEquals("function_call_output", output.optString("type"));
        assertEquals("c1", output.optString("call_id"));
        assertEquals("Nothing relevant in memory.", output.optString("output"));

        assertEquals("Still here.", brain.ask("Hello?"));   // stays on the Responses API, with the conversation so far
        assertEquals("/v1/responses", paths.get(3));
        assertEquals(3, requests.get(3).optJSONArray("input").length());
    }

    @Test
    public void saysSoOnceWhenTheModelCannotUseTools() throws Exception {
        reply(404, "{'error':{'message':'No endpoints found that support tool use.'}}");
        reply(200, "{'choices':[{'message':{'role':'assistant','content':'Hi.'}}]}");
        reply(200, "{'choices':[{'message':{'role':'assistant','content':'Again.'}}]}");
        Brain brain = brain("openrouter");

        assertEquals(Brain.NO_TOOLS_NOTE + " Hi.", brain.ask("Hi"));
        assertFalse(requests.get(1).has("tools"));
        assertEquals("Again.", brain.ask("Hi again"));
    }

    @Test
    public void aBadKeyIsExplainedAndTheConversationIsLeftAsItWas() throws Exception {
        reply(401, "{'error':{'message':'Incorrect API key provided'}}");
        Brain brain = brain("openai");
        try {
            brain.ask("Hi");
            fail("expected an error");
        } catch (Brain.BrainError e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("OpenAI didn't accept this key."));
        }
        assertEquals(0, brain.exportHistory().length());
    }

    @Test
    public void givesUpAfterTooManySteps() throws Exception {
        for (int i = 0; i < Brain.MAX_STEPS; i++) {
            reply(200, "{'stop_reason':'tool_use','content':[{'type':'tool_use','id':'t" + i + "','name':'list_tasks','input':{}}]}");
        }
        assertEquals("That took more steps than I can manage.", brain("anthropic").ask("Loop"));
        assertEquals(Brain.MAX_STEPS, requests.size());
    }

    @Test
    public void longConversationsAreTrimmedToStartOnAUserMessage() throws Exception {
        Brain brain = brain("openai");
        for (int i = 0; i < 30; i++) {
            reply(200, "{'choices':[{'message':{'role':'assistant','content':'ok " + i + "'}}]}");
            brain.ask("message " + i);
        }
        JSONArray history = brain.exportHistory();
        assertTrue(history.length() <= Brain.MAX_HISTORY);
        assertEquals("user", history.optJSONObject(0).optString("role"));

        Brain restored = brain("openai");
        restored.importHistory(history);
        reply(200, "{'choices':[{'message':{'role':'assistant','content':'back'}}]}");
        assertEquals("back", restored.ask("still there?"));
        assertEquals(history.length() + 2, requests.get(requests.size() - 1).optJSONArray("messages").length());
    }

    // ------------------------------------------------------------------ providers
    @Test
    public void listsChatModelsAndSuggestsOne() throws Exception {
        reply(200, "{'data':[{'id':'text-embedding-3-large'},{'id':'gpt-4o'},{'id':'gpt-5-mini-2025'},{'id':'whisper-1'},{'id':'gpt-5-mini'}]}");
        Providers.Provider openai = Providers.get("openai");
        List<String> models = Providers.listModels(openai, base + "/v1/", "k");
        assertEquals(Arrays.asList("gpt-4o", "gpt-5-mini", "gpt-5-mini-2025"), models);
        assertEquals("/v1/models", paths.get(0));
        assertEquals("gpt-5-mini", Providers.suggestModel(openai, models));

        reply(200, "{'data':[{'id':'claude-opus-9'},{'id':'claude-sonnet-9'},{'id':'claude-sonnet-8'}]}");
        Providers.Provider anthropic = Providers.get("anthropic");
        List<String> claude = Providers.listModels(anthropic, base, "k");
        assertEquals("x-api-key k", auth.get(1));
        assertEquals("claude-sonnet-9", Providers.suggestModel(anthropic, claude));

        reply(200, "{'models':[{'name':'models/gemini-2.5-flash'},{'name':'models/gemini-2.5-flash-image'}]}");
        assertEquals(Arrays.asList("gemini-2.5-flash"), Providers.listModels(Providers.get("gemini"), base, "k"));
    }

    @Test
    public void explainsProviderErrorsInPlainWords() throws Exception {
        reply(429, "{'error':{'message':'slow down'}}");
        try {
            Providers.listModels(Providers.get("groq"), base, "k");
            fail("expected an error");
        } catch (Providers.ProviderError e) {
            assertEquals("Groq says there have been too many requests. Wait a minute and try again.", e.getMessage());
        }
        assertTrue(Providers.explainHttpError(402, "", "X").contains("no credit"));
        assertTrue(Providers.explainHttpError(503, "", "X").contains("having problems"));
        assertEquals("X returned an error (400): bad thing", Providers.explainHttpError(400, "{\"error\":{\"message\":\"bad thing\"}}", "X"));
        assertTrue(Brain.toolsUnsupported("this model does not support tools"));
        assertFalse(Brain.toolsUnsupported("invalid schema for function 'remember'"));
    }

    // ------------------------------------------------------------------ memory and tasks
    @Test
    public void memoryIsSavedSearchedUpdatedAndForgotten() throws Exception {
        CoreTools tools = new CoreTools(memory, tasks);
        tools.run("remember", J.obj("text", "The user's robotics project uses an Arduino Mega.", "category", "project"));
        tools.run("remember", J.obj("text", "The user prefers tea to coffee.", "category", "preference"));
        assertTrue(tools.run("remember", J.obj("text", "The user's robotics project uses an Arduino Mega!")).startsWith("Updated existing memory #1"));

        assertEquals("#1 (fact): The user's robotics project uses an Arduino Mega!", tools.run("recall", J.obj("query", "robot arduino")));
        assertTrue(tools.run("recall", new JSONObject()).startsWith("#2 (preference)"));
        assertEquals("Nothing relevant in memory.", tools.run("recall", J.obj("query", "holiday plans")));

        MemoryStore reloaded = new MemoryStore(new File(folder, "memory.json"));
        assertEquals(2, reloaded.size());
        assertTrue(reloaded.summary(10).contains("tea to coffee"));

        assertEquals("Deleted: The user prefers tea to coffee.", tools.run("forget", J.obj("memory_ids", J.arr(2))));
        assertEquals("No memories with those ids.", tools.run("forget", J.obj("memory_ids", J.arr(99))));
        assertEquals(1, memory.size());
    }

    @Test
    public void tasksAreSortedBySoonestAndDescribed() throws Exception {
        CoreTools tools = new CoreTools(memory, tasks);
        tools.run("add_task", J.obj("title", "Someday thing"));
        tools.run("add_task", J.obj("title", "History essay", "due", "2031-03-10", "kind", "assignment", "subject", "History"));
        tools.run("add_task", J.obj("title", "Chemistry test", "due", "2031-03-04 09:30", "kind", "test", "priority", 1));
        try {
            tools.run("add_task", J.obj("title", "Bad", "due", "next friday"));
            fail("expected an error");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("must look like"));
        }

        String listed = tools.run("list_tasks", new JSONObject());
        String[] lines = listed.split("\n");
        assertTrue(lines[0], lines[0].startsWith("#3 [test] Chemistry test - due "));
        assertTrue(lines[0], lines[0].contains("at 9:30 AM") && lines[0].endsWith("high priority"));
        assertTrue(lines[1], lines[1].startsWith("#2 [assignment] History essay (History) - due "));
        assertTrue(lines[2], lines[2].startsWith("#1 Someday thing"));

        assertEquals("Marked done: Chemistry test.", tools.run("complete_task", J.obj("task_id", 3)));
        assertEquals("No task #42.", tools.run("complete_task", J.obj("task_id", 42)));
        assertEquals("Deleted: Someday thing.", tools.run("delete_task", J.obj("task_id", 1)));
        assertEquals(1, new TaskStore(new File(folder, "tasks.json")).openCount());
        assertTrue(tools.run("list_tasks", J.obj("include_done", true)).contains("[done]"));

        LocalDateTime now = LocalDateTime.of(2031, 3, 3, 12, 0);
        assertEquals("due tomorrow at 9:30 AM", TaskStore.describeDue(TaskStore.parseDue("2031-03-04 09:30"), now));
        assertEquals("due today", TaskStore.describeDue(TaskStore.parseDue("2031-03-03"), now));
        assertEquals("due Friday (4 days)", TaskStore.describeDue(TaskStore.parseDue("2031-03-07"), now));
        assertEquals("OVERDUE (was due Sat Mar 1)", TaskStore.describeDue(TaskStore.parseDue("2031-03-01"), now));
        assertNull(TaskStore.parseDue(""));
    }
}

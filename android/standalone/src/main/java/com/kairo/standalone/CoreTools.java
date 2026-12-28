package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** The tools that only need KAIRO's own data: long-term memory and the task list. */
class CoreTools implements ToolBox {
    protected final MemoryStore memory;
    protected final TaskStore tasks;

    CoreTools(MemoryStore memory, TaskStore tasks) {
        this.memory = memory;
        this.tasks = tasks;
    }

    // ------------------------------------------------------------------ describing tools to the AI
    static JSONObject string(String description) {
        return J.obj("type", "string", "description", description);
    }

    static JSONObject integer(String description) {
        return J.obj("type", "integer", "description", description);
    }

    static JSONObject bool(String description) {
        return J.obj("type", "boolean", "description", description);
    }

    static JSONObject choice(String description, String... options) {
        return J.obj("type", "string", "description", description, "enum", J.arr((Object[]) options));
    }

    /** properties: name, schema, name, schema... A name ending in "!" is required. */
    static JSONObject tool(String name, String description, Object... properties) {
        JSONObject props = new JSONObject();
        JSONArray required = new JSONArray();
        try {
            for (int i = 0; i + 1 < properties.length; i += 2) {
                String key = String.valueOf(properties[i]);
                if (key.endsWith("!")) {
                    key = key.substring(0, key.length() - 1);
                    required.put(key);
                }
                props.put(key, properties[i + 1]);
            }
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
        return J.obj("name", name, "description", description,
                "parameters", J.obj("type", "object", "properties", props, "required", required));
    }

    @Override
    public JSONArray specs() {
        JSONArray specs = new JSONArray();
        specs.put(tool("remember", "Save something to long-term memory so it's available in future conversations. "
                        + "Use when the user asks you to remember something, states a lasting preference, or shares "
                        + "lasting facts about their projects, school or people. Write it as a self-contained "
                        + "statement. Never store passwords, codes or other secrets.",
                "text!", string("The fact to remember, as a complete sentence."),
                "category", choice("What kind of memory this is.", "preference", "project", "person", "school", "device", "fact")));
        specs.put(tool("recall", "Search long-term memory. Use whenever earlier knowledge about the user could help, "
                        + "and when they ask what you remember. Leave query empty to list the most recent memories.",
                "query", string("What to look for, e.g. \"robotics project\" or \"music taste\"."),
                "category", string("Optional filter: preference, project, person, school, device or fact.")));
        specs.put(tool("forget", "Permanently delete memories by their # id (use recall first to find the ids). Use "
                        + "when the user says to forget something.",
                "memory_ids!", J.obj("type", "array", "items", J.obj("type", "integer"),
                        "description", "The ids to delete, e.g. [3, 7].")));
        specs.put(tool("add_task", "Add a task, homework assignment, test, project or study session to the user's "
                        + "task list. Work out relative dates (\"Friday\", \"next week\") from the current time.",
                "title!", string("What needs doing, e.g. \"Chapter 5 worksheet\"."),
                "due", string("Due date as \"YYYY-MM-DD\" or \"YYYY-MM-DD HH:MM\" (24h). Empty if none."),
                "kind", choice("The kind of task.", "task", "assignment", "test", "project", "study"),
                "subject", string("School subject or project name. Optional."),
                "priority", integer("1 high, 2 normal, 3 low."),
                "notes", string("Optional extra details.")));
        specs.put(tool("list_tasks", "List the user's tasks, assignments, tests and deadlines, soonest first, with "
                        + "overdue items flagged. Use for \"what's due\", \"what homework do I have\", planning the day.",
                "subject", string("Optional filter by subject or project."),
                "kind", string("Optional filter: task, assignment, test, project or study."),
                "include_done", bool("Also show completed items.")));
        specs.put(tool("complete_task", "Mark a task as done (use list_tasks to find its # id).",
                "task_id!", integer("The task's # id.")));
        specs.put(tool("delete_task", "Permanently delete a task. Only when the user clearly asks to delete or remove "
                        + "it (otherwise use complete_task).",
                "task_id!", integer("The task's # id.")));
        return specs;
    }

    @Override
    public String run(String name, JSONObject args) throws Exception {
        switch (name) {
            case "remember": {
                MemoryStore.Added added = memory.add(J.str(args, "text"), J.str(args, "category"));
                return (added.isNew ? "Remembered #" : "Updated existing memory #") + added.item.optInt("id") + ": "
                        + J.str(added.item, "text");
            }
            case "recall": {
                List<JSONObject> found = memory.search(J.str(args, "query"), J.str(args, "category"), 8);
                return found.isEmpty() ? "Nothing relevant in memory." : MemoryStore.format(found);
            }
            case "forget": {
                List<Integer> ids = new ArrayList<>();
                JSONArray given = args.optJSONArray("memory_ids");
                for (int i = 0; given != null && i < given.length(); i++) ids.add(given.optInt(i, -1));
                if (given == null && args.has("memory_ids")) ids.add(args.optInt("memory_ids", -1));
                List<JSONObject> removed = memory.delete(ids);
                if (removed.isEmpty()) return "No memories with those ids.";
                StringBuilder text = new StringBuilder("Deleted: ");
                for (int i = 0; i < removed.size(); i++) text.append(i > 0 ? "; " : "").append(J.str(removed.get(i), "text"));
                return text.toString();
            }
            case "add_task": {
                JSONObject item = tasks.add(J.str(args, "title"), J.str(args, "due"), J.str(args, "kind"),
                        J.str(args, "subject"), args.optInt("priority", 2), J.str(args, "notes"));
                List<JSONObject> one = new ArrayList<>();
                one.add(item);
                return "Added " + TaskStore.format(one);
            }
            case "list_tasks": {
                boolean includeDone = args.optBoolean("include_done", false);
                List<JSONObject> list = tasks.list(J.str(args, "subject"), J.str(args, "kind"), includeDone);
                if (list.isEmpty()) return includeDone ? "No tasks." : "No open tasks.";
                return TaskStore.format(list);
            }
            case "complete_task": {
                JSONObject item = tasks.setDone(args.optInt("task_id", -1));
                return item != null ? "Marked done: " + J.str(item, "title") + "." : "No task #" + args.optInt("task_id", -1) + ".";
            }
            case "delete_task": {
                JSONObject item = tasks.delete(args.optInt("task_id", -1));
                return item != null ? "Deleted: " + J.str(item, "title") + "." : "No task #" + args.optInt("task_id", -1) + ".";
            }
            default:
                return "Unknown tool " + name + ".";
        }
    }
}

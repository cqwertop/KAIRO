package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

/** A set of tools the AI can call. */
interface ToolBox {
    /** One entry per tool: {"name", "description", "parameters": JSON schema}. */
    JSONArray specs();

    /** Runs a tool and returns what happened, in words the AI can report back. */
    String run(String name, JSONObject args) throws Exception;
}

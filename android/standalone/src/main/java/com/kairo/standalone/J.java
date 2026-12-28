package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

/** Null-safe JSON helpers. (Android's optString turns a JSON null into the text "null"; these don't.) */
final class J {
    private J() {
    }

    static String str(JSONObject object, String key) {
        if (object == null || object.isNull(key)) return "";
        Object value = object.opt(key);
        return value == null ? "" : String.valueOf(value);
    }

    static JSONObject obj(Object... pairs) {
        JSONObject object = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) object.put(String.valueOf(pairs[i]), pairs[i + 1]);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
        return object;
    }

    static JSONArray arr(Object... items) {
        JSONArray array = new JSONArray();
        for (Object item : items) array.put(item);
        return array;
    }

    static JSONObject parse(String text) {
        try {
            return new JSONObject(text == null || text.trim().isEmpty() ? "{}" : text);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static JSONArray copy(JSONArray array) {
        try {
            return new JSONArray(array.toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }
}

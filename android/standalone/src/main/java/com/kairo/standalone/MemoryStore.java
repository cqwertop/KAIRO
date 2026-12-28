package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Long-term memory: things the user asks KAIRO to remember about them, their preferences and their projects.
 * Stored as plain JSON in the app's private storage on this phone. Search is by keyword.
 */
final class MemoryStore {
    static final List<String> CATEGORIES = Arrays.asList("preference", "project", "person", "school", "device", "fact");
    private static final Set<String> STOP = new HashSet<>(Arrays.asList("the", "a", "an", "my", "i", "is", "are", "to",
            "of", "and", "in", "on", "for", "me", "about", "what", "do", "you", "user", "users"));
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+");

    private final File file;
    private final List<JSONObject> items = new ArrayList<>();

    MemoryStore(File file) {
        this.file = file;
        JSONArray saved = Storage.readArray(file);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item != null) items.add(item);
        }
    }

    static Set<String> words(String text) {
        Set<String> words = new HashSet<>();
        Matcher matcher = WORD.matcher(text == null ? "" : text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            if (word.length() > 1 && !STOP.contains(word)) words.add(word);
        }
        return words;
    }

    /** Result of {@link #add}: the stored item and whether it is new (false = an existing memory was updated). */
    static final class Added {
        final JSONObject item;
        final boolean isNew;

        Added(JSONObject item, boolean isNew) {
            this.item = item;
            this.isNew = isNew;
        }
    }

    synchronized Added add(String text, String category) {
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) throw new IllegalArgumentException("There's nothing to remember.");
        String kind = CATEGORIES.contains(category) ? category : "fact";
        Set<String> incoming = words(clean);
        for (JSONObject item : items) {
            Set<String> existing = words(J.str(item, "text"));
            if (!incoming.isEmpty() && (existing.equals(incoming) || overlap(existing, incoming) >= 0.8)) {
                put(item, "text", clean);
                put(item, "category", kind);
                put(item, "updated", now());
                save();
                return new Added(item, false);
            }
        }
        int id = 1;
        for (JSONObject item : items) id = Math.max(id, item.optInt("id") + 1);
        JSONObject item = J.obj("id", id, "text", clean, "category", kind, "created", now());
        items.add(item);
        save();
        return new Added(item, true);
    }

    private static double overlap(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int shared = 0;
        for (String word : a) if (b.contains(word)) shared++;
        return shared / (double) Math.max(a.size(), b.size());
    }

    /** The best matches for a query; with no query, the most recent memories. */
    synchronized List<JSONObject> search(String query, String category, int limit) {
        Set<String> wanted = words(query);
        List<JSONObject> pool = all(category);
        List<JSONObject> found = new ArrayList<>();
        if (wanted.isEmpty()) {
            for (int i = pool.size() - 1; i >= 0 && found.size() < limit; i--) found.add(pool.get(i));
            return found;
        }
        List<double[]> scored = new ArrayList<>();
        for (int i = 0; i < pool.size(); i++) {
            Set<String> have = words(J.str(pool.get(i), "text") + " " + J.str(pool.get(i), "category"));
            double score = 0;
            for (String word : wanted) {
                if (have.contains(word)) {
                    score += 1;
                    continue;
                }
                for (String other : have) {
                    if (other.length() > 3 && word.length() > 3 && (other.startsWith(word) || word.startsWith(other))) {
                        score += 0.6;
                        break;
                    }
                }
            }
            if (score > 0) scored.add(new double[]{score, i});
        }
        scored.sort((x, y) -> y[0] != x[0] ? Double.compare(y[0], x[0]) : Double.compare(y[1], x[1]));
        for (int i = 0; i < scored.size() && i < limit; i++) found.add(pool.get((int) scored.get(i)[1]));
        return found;
    }

    synchronized List<JSONObject> all(String category) {
        List<JSONObject> result = new ArrayList<>();
        for (JSONObject item : items) {
            if (category == null || category.isEmpty() || category.equals(J.str(item, "category"))) result.add(item);
        }
        return result;
    }

    synchronized List<JSONObject> delete(Collection<Integer> ids) {
        List<JSONObject> removed = new ArrayList<>();
        for (int i = items.size() - 1; i >= 0; i--) {
            if (ids.contains(items.get(i).optInt("id"))) removed.add(0, items.remove(i));
        }
        if (!removed.isEmpty()) save();
        return removed;
    }

    synchronized void clear() {
        items.clear();
        save();
    }

    synchronized int size() {
        return items.size();
    }

    /** The most recent memories, one per line, for the system prompt. */
    synchronized String summary(int limit) {
        StringBuilder text = new StringBuilder();
        for (int i = Math.max(0, items.size() - limit); i < items.size(); i++) {
            text.append("- ").append(J.str(items.get(i), "text")).append('\n');
        }
        return text.toString().trim();
    }

    static String format(List<JSONObject> list) {
        StringBuilder text = new StringBuilder();
        for (JSONObject item : list) {
            if (text.length() > 0) text.append('\n');
            text.append('#').append(item.optInt("id")).append(" (").append(J.str(item, "category")).append("): ")
                    .append(J.str(item, "text"));
        }
        return text.toString();
    }

    private static String now() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (Exception ignored) {
        }
    }

    private void save() {
        Storage.write(file, new JSONArray(items).toString());
    }

    /** Reading and writing the small JSON files KAIRO keeps (memory, tasks, the conversation). */
    static final class Storage {
        private Storage() {
        }

        static String read(File file) {
            try {
                return file.exists() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
            } catch (Exception e) {
                return "";
            }
        }

        static JSONArray readArray(File file) {
            try {
                String text = read(file);
                return text.trim().isEmpty() ? new JSONArray() : new JSONArray(text);
            } catch (Exception e) {
                return new JSONArray();
            }
        }

        /** Writes to a temporary file first, so a crash half-way can't leave a broken file behind. */
        static synchronized void write(File file, String text) {
            try {
                File parent = file.getParentFile();
                if (parent != null) parent.mkdirs();
                File partial = new File(file.getPath() + ".part");
                try (FileOutputStream out = new FileOutputStream(partial)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
                if (!partial.renameTo(file)) {
                    file.delete();
                    partial.renameTo(file);
                }
            } catch (Exception ignored) {
                // Memory is best-effort: a failed save must not break the conversation.
            }
        }
    }
}

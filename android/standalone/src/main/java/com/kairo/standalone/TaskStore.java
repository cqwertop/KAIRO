package com.kairo.standalone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Tasks, homework, tests and project deadlines, kept on this phone. KAIRO never submits schoolwork - this only
 * keeps track of it. Mirrors tasks.py in the desktop app.
 */
final class TaskStore {
    static final List<String> KINDS = Arrays.asList("task", "assignment", "test", "project", "study");

    private final File file;
    private final List<JSONObject> items = new ArrayList<>();

    TaskStore(File file) {
        this.file = file;
        JSONArray saved = MemoryStore.Storage.readArray(file);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject item = saved.optJSONObject(i);
            if (item != null) items.add(item);
        }
    }

    /** Accepts "YYYY-MM-DD" (end of that day) or "YYYY-MM-DD HH:MM" / ISO. Empty gives null. */
    static LocalDateTime parseDue(String due) {
        String text = due == null ? "" : due.trim();
        if (text.isEmpty()) return null;
        try {
            if (text.length() == 10) return LocalDate.parse(text).atTime(23, 59);
            String iso = text.replace(' ', 'T');
            return LocalDateTime.parse(iso.length() == 16 ? iso + ":00" : iso);
        } catch (Exception e) {
            throw new IllegalArgumentException("Due date \"" + text + "\" must look like 2026-12-01 or 2026-12-01 15:30.");
        }
    }

    static String describeDue(LocalDateTime due, LocalDateTime now) {
        long days = ChronoUnit.DAYS.between(now.toLocalDate(), due.toLocalDate());
        String clock = due.getHour() == 23 && due.getMinute() == 59 ? ""
                : " at " + due.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US));
        String date = due.format(DateTimeFormatter.ofPattern("EEE MMM d", Locale.US));
        if (due.isBefore(now)) return "OVERDUE (was due " + date + clock + ")";
        if (days == 0) return "due today" + clock;
        if (days == 1) return "due tomorrow" + clock;
        if (days < 7) return "due " + due.format(DateTimeFormatter.ofPattern("EEEE", Locale.US)) + clock + " (" + days + " days)";
        return "due " + date + clock + " (" + days + " days)";
    }

    synchronized JSONObject add(String title, String due, String kind, String subject, int priority, String notes) {
        String clean = title == null ? "" : title.trim();
        if (clean.isEmpty()) throw new IllegalArgumentException("A task needs a title.");
        LocalDateTime parsed = parseDue(due);
        int id = 1;
        for (JSONObject item : items) id = Math.max(id, item.optInt("id") + 1);
        JSONObject item = J.obj("id", id, "title", clean, "due", parsed == null ? "" : parsed.toString(),
                "kind", KINDS.contains(kind) ? kind : "task", "subject", subject == null ? "" : subject.trim(),
                "priority", Math.max(1, Math.min(3, priority)), "notes", notes == null ? "" : notes.trim(),
                "done", false, "created", LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        items.add(item);
        save();
        return item;
    }

    /** Open tasks, soonest first (tasks without a date last), then by priority. */
    synchronized List<JSONObject> list(String subject, String kind, boolean includeDone) {
        List<JSONObject> result = new ArrayList<>();
        for (JSONObject item : items) {
            if (item.optBoolean("done") && !includeDone) continue;
            if (subject != null && !subject.isEmpty()
                    && !J.str(item, "subject").toLowerCase(Locale.ROOT).contains(subject.toLowerCase(Locale.ROOT))) continue;
            if (kind != null && !kind.isEmpty() && !kind.equals(J.str(item, "kind"))) continue;
            result.add(item);
        }
        result.sort((a, b) -> {
            if (a.optBoolean("done") != b.optBoolean("done")) return a.optBoolean("done") ? 1 : -1;
            String dueA = J.str(a, "due"), dueB = J.str(b, "due");
            if (dueA.isEmpty() != dueB.isEmpty()) return dueA.isEmpty() ? 1 : -1;
            int byDue = dueA.compareTo(dueB);
            return byDue != 0 ? byDue : Integer.compare(a.optInt("priority", 2), b.optInt("priority", 2));
        });
        return result;
    }

    synchronized int openCount() {
        int count = 0;
        for (JSONObject item : items) if (!item.optBoolean("done")) count++;
        return count;
    }

    synchronized JSONObject setDone(int id) {
        for (JSONObject item : items) {
            if (item.optInt("id") == id) {
                try {
                    item.put("done", true);
                } catch (Exception ignored) {
                }
                save();
                return item;
            }
        }
        return null;
    }

    synchronized JSONObject delete(int id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).optInt("id") == id) {
                JSONObject removed = items.remove(i);
                save();
                return removed;
            }
        }
        return null;
    }

    static String format(List<JSONObject> list) {
        LocalDateTime now = LocalDateTime.now();
        StringBuilder text = new StringBuilder();
        for (JSONObject item : list) {
            if (text.length() > 0) text.append('\n');
            text.append('#').append(item.optInt("id")).append(' ');
            if (item.optBoolean("done")) text.append("[done] ");
            String kind = J.str(item, "kind");
            if (!kind.isEmpty() && !"task".equals(kind)) text.append('[').append(kind).append("] ");
            text.append(J.str(item, "title"));
            String subject = J.str(item, "subject");
            if (!subject.isEmpty()) text.append(" (").append(subject).append(')');
            String due = J.str(item, "due");
            if (!due.isEmpty() && !item.optBoolean("done")) {
                try {
                    text.append(" - ").append(describeDue(LocalDateTime.parse(due), now));
                } catch (Exception ignored) {
                }
            }
            if (item.optInt("priority", 2) == 1) text.append(" - high priority");
            String notes = J.str(item, "notes");
            if (!notes.isEmpty()) text.append(" - ").append(notes);
        }
        return text.toString();
    }

    private void save() {
        MemoryStore.Storage.write(file, new JSONArray(items).toString());
    }
}

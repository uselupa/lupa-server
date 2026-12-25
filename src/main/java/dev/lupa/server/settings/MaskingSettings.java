package dev.lupa.server.settings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * What the agents hide in the values they capture. Whoever runs the server owns these rules: the
 * lists below are only where it starts, and every entry can be changed from the Settings page.
 * An agent that cannot reach the server keeps the same starting rules, so nothing is shown by accident.
 */
public final class MaskingSettings {

    /** Nothing is hidden until the person who runs the server says so on the Settings page. */
    public static final List<String> DEFAULT_NAMES = List.of();
    public static final List<String> DEFAULT_BODY_NAMES = List.of();
    /** What an agent can hide by how it looks. The server hides by name only, and an agent hides all of these until it is told not to. */
    private static final List<String> SHAPES = List.of("email", "phone", "card", "iban", "token", "urlLogin");

    private static final List<String> LISTS = List.of("names", "bodyNames", "showOnly");
    /** What the answer to a reading holds besides the lists, now or before 0.43: a script may send all of it back. */
    private static final List<String> IGNORED = List.of("shapes", "version", "defaults");

    private final JsonLines file;
    private Map<String, Object> current;

    public MaskingSettings(JsonLines file) {
        this.file = file;
        List<Map<String, Object>> stored = file.tail(1);
        this.current = stored.isEmpty() ? defaults() : stored.get(0);
        this.current.remove("shapes");   // written by an older version
    }

    private static Map<String, Object> defaults() {
        return Json.object("version", 1L, "names", new ArrayList<Object>(DEFAULT_NAMES), "bodyNames", new ArrayList<Object>(DEFAULT_BODY_NAMES),
                "showOnly", new ArrayList<Object>());
    }

    /** What changed between two sets of rules, in words for the history. */
    public static String difference(Map<String, Object> before, Map<String, Object> after) {
        List<String> parts = new ArrayList<>();
        changed(parts, before, after, "names", "hides ", "stopped hiding ", "");
        changed(parts, before, after, "bodyNames", "hides ", "stopped hiding ", " in bodies");
        changed(parts, before, after, "showOnly", "shows only the listed names, added ", "removed from the only names shown: ", "");
        return parts.isEmpty() ? "saved without a change" : String.join("; ", parts);
    }

    private static void changed(List<String> parts, Map<String, Object> before, Map<String, Object> after, String list, String added, String gone, String where) {
        List<Object> more = new ArrayList<>(Json.list(after, list));
        more.removeAll(Json.list(before, list));
        List<Object> less = new ArrayList<>(Json.list(before, list));
        less.removeAll(Json.list(after, list));
        if (!more.isEmpty()) {
            parts.add(added + few(more) + where);
        }
        if (!less.isEmpty()) {
            parts.add(gone + few(less) + where);
        }
    }

    private static String few(List<Object> names) {
        List<String> first = new ArrayList<>();
        for (Object name : names.subList(0, Math.min(10, names.size()))) {
            first.add(String.valueOf(name));
        }
        return String.join(", ", first) + (names.size() > 10 ? " and " + (names.size() - 10) + " more" : "");
    }

    /** The rules as they go to an agent: with hiding by shape switched off, because what is hidden is decided by the names alone. */
    public synchronized Map<String, Object> forAgents() {
        Map<String, Object> off = new LinkedHashMap<>();
        for (String shape : SHAPES) {
            off.put(shape, Boolean.FALSE);
        }
        Map<String, Object> rules = get();
        rules.put("shapes", off);
        return rules;
    }

    public synchronized Map<String, Object> get() {
        return new LinkedHashMap<>(current);
    }

    public synchronized long version() {
        return Json.number(current, "version", 1);
    }

    public Map<String, Object> defaultRules() {
        return defaults();
    }

    /** Replaces the lists that are given. Throws {@link IllegalArgumentException} with a message for the person if they are not valid. */
    public synchronized Map<String, Object> update(Map<String, Object> request) {
        // A list that is misspelled or left out must not count as an empty one: that would show what was hidden, and nobody would be told.
        for (String key : request.keySet()) {
            if (!LISTS.contains(key) && !IGNORED.contains(key)) {
                throw new IllegalArgumentException("'" + key + "' is not a list this server knows; the lists are names, bodyNames and showOnly");
            }
            if (LISTS.contains(key) && !(request.get(key) instanceof List)) {
                throw new IllegalArgumentException("'" + key + "' has to be a list, an empty one is []");
            }
        }
        if (LISTS.stream().noneMatch(request::containsKey)) {
            throw new IllegalArgumentException("send at least one of the lists names, bodyNames and showOnly; a list that is left out stays as it is");
        }
        List<Object> names = clean(request, "names");
        List<Object> bodyNames = clean(request, "bodyNames");
        List<Object> showOnly = clean(request, "showOnly");
        Map<String, Object> next = Json.object("version", version() + 1, "names", names, "bodyNames", bodyNames, "showOnly", showOnly);
        file.replace(List.of(next));
        current = next;
        return get();
    }

    private List<Object> clean(Map<String, Object> request, String key) {
        List<Object> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (Object item : Json.list(request.containsKey(key) ? request : current, key)) {
            String name = String.valueOf(item).trim();
            if (name.isEmpty()) {
                continue;
            }
            if (name.length() > 60 || !name.matches("[\\p{L}\\p{N}_ .$-]+")) {
                throw new IllegalArgumentException("'" + name + "' is not a name: use letters, digits, spaces, dots, dashes and underscores, up to 60 characters");
            }
            if (seen.add(name.toLowerCase(java.util.Locale.ROOT))) {
                out.add(name);
            }
        }
        if (out.size() > 500) {
            throw new IllegalArgumentException("a list can hold at most 500 names");
        }
        return out;
    }
}

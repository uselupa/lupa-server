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
    /** Shapes of text that are hidden wherever they appear, whatever the field is called. */
    public static final List<String> SHAPES = List.of("email", "phone", "card", "iban", "token", "urlLogin");

    private final JsonLines file;
    private Map<String, Object> current;

    public MaskingSettings(JsonLines file) {
        this.file = file;
        List<Map<String, Object>> stored = file.tail(1);
        this.current = stored.isEmpty() ? defaults() : stored.get(0);
        // What is hidden is decided by the names alone: a value is not hidden for how it looks.
        this.current.put("shapes", defaults().get("shapes"));
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> shapes = new LinkedHashMap<>();
        for (String shape : SHAPES) {
            shapes.put(shape, Boolean.FALSE);
        }
        return Json.object("version", 1L, "names", new ArrayList<Object>(DEFAULT_NAMES), "bodyNames", new ArrayList<Object>(DEFAULT_BODY_NAMES),
                "shapes", shapes, "showOnly", new ArrayList<Object>());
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

    /** Replaces the rules. Throws {@link IllegalArgumentException} with a message for the person if they are not valid. */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> update(Map<String, Object> request) {
        List<Object> names = clean(request, "names");
        List<Object> bodyNames = clean(request, "bodyNames");
        List<Object> showOnly = clean(request, "showOnly");
        Map<String, Object> shapes = (Map<String, Object>) defaults().get("shapes");
        Map<String, Object> next = Json.object("version", version() + 1, "names", names, "bodyNames", bodyNames, "shapes", shapes, "showOnly", showOnly);
        file.replace(List.of(next));
        current = next;
        return get();
    }

    private static List<Object> clean(Map<String, Object> request, String key) {
        List<Object> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (Object item : Json.list(request, key)) {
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

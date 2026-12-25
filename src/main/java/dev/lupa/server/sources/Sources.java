package dev.lupa.server.sources;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The source files of the watched applications, read from checkouts on this machine
 * ({@code --sources /path/to/checkout,/another}). The web screen shows a class's file so that a
 * watch can be put on the line itself. Only {@code .java} and {@code .py} files under the given
 * folders are ever read, and nothing is written.
 */
public final class Sources {

    private static final long MAX_FILE_BYTES = 1_000_000;
    private static final int MAX_FILES = 200_000;
    private static final long REFRESH_MILLIS = 60_000;

    private final List<Path> roots = new ArrayList<>();
    private Map<String, List<Path>> byFileName = new HashMap<>();
    private long indexedAt;
    private long indexTook;

    public Sources(String folders) {
        if (folders != null) {
            for (String folder : folders.split(",")) {
                if (!folder.isBlank()) {
                    roots.add(Path.of(folder.trim()).toAbsolutePath().normalize());
                }
            }
        }
    }

    public boolean configured() {
        return !roots.isEmpty();
    }

    /** One file found for a class: its path inside the checkout, its text and the checkout's commit. */
    public static final class Found {
        public final String file;
        public final List<String> lines;
        public final String commit;

        Found(String file, List<String> lines, String commit) {
            this.file = file;
            this.lines = lines;
            this.commit = commit;
        }
    }

    /** The source of a class such as {@code com.shop.OrderService} or {@code com.shop.Order$Line}; null if not found. */
    public synchronized Found find(String className) {
        if (roots.isEmpty() || className == null || !className.matches("[\\w.$]{1,200}")) {
            return null;
        }
        if (System.currentTimeMillis() - indexedAt > REFRESH_MILLIS) {
            index();
        }
        Found found = look(className);
        if (found == null && System.currentTimeMillis() - indexedAt > Math.max(2000, 10 * indexTook)) {
            index();   // perhaps a file that was added since; not more often than the folders can be read
            found = look(className);
        }
        return found;
    }

    private Found look(String className) {
        String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
        // A Java class is one file named after it. A Python module is a file named after it, or the
        // __init__ file of a folder named after it.
        List<String> suffixes = List.of(outer.replace('.', '/') + ".java", outer.replace('.', '/') + ".py",
                outer.replace('.', '/') + "/__init__.py");
        List<Path> candidates = new ArrayList<>();
        for (String suffix : suffixes) {
            for (Path candidate : byFileName.getOrDefault(suffix.substring(suffix.lastIndexOf('/') + 1), List.of())) {
                if (candidate.toString().replace('\\', '/').endsWith("/" + suffix)) {
                    candidates.add(candidate);
                }
            }
        }
        for (Path candidate : candidates) {
            try {
                if (Files.size(candidate) > MAX_FILE_BYTES) {
                    continue;
                }
                Path root = rootOf(candidate);
                List<String> lines = Files.readAllLines(candidate, StandardCharsets.UTF_8);
                return new Found(root.relativize(candidate).toString().replace('\\', '/'), lines, commit(root));
            } catch (IOException | RuntimeException unreadable) {
                // try the next file with this name
            }
        }
        return null;
    }

    private Path rootOf(Path file) {
        for (Path root : roots) {
            if (file.startsWith(root)) {
                return root;
            }
        }
        return file.getParent();
    }

    private void index() {
        long began = System.currentTimeMillis();
        Map<String, List<Path>> found = new HashMap<>();
        int[] count = {0};
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root, 40)) {
                walk.filter(path -> path.getFileName() != null && (path.getFileName().toString().endsWith(".java")
                                || path.getFileName().toString().endsWith(".py")))
                        .filter(path -> !path.toString().contains(java.io.File.separator + ".git" + java.io.File.separator))
                        .limit(MAX_FILES)
                        .forEach(path -> {
                            if (count[0]++ < MAX_FILES) {
                                found.computeIfAbsent(path.getFileName().toString(), key -> new ArrayList<>()).add(path.normalize());
                            }
                        });
            } catch (IOException | RuntimeException unreadable) {
                // a folder that cannot be walked simply offers no files
            }
        }
        byFileName = found;
        indexedAt = System.currentTimeMillis();
        indexTook = indexedAt - began;
    }

    /** The short commit the checkout is at, read from its .git folder; empty when it is not a Git checkout. */
    static String commit(Path root) {
        try {
            Path git = root.resolve(".git");
            for (Path up = root; !Files.isDirectory(git) && up.getParent() != null; up = up.getParent()) {
                git = up.getParent().resolve(".git");
            }
            if (!Files.isDirectory(git)) {
                return "";
            }
            String head = Files.readString(git.resolve("HEAD"), StandardCharsets.UTF_8).trim();
            if (!head.startsWith("ref:")) {
                return shorten(head);
            }
            String ref = head.substring(4).trim();
            if (!ref.matches("[\\w./-]{1,200}") || ref.contains("..")) {
                return "";
            }
            Path loose = git.resolve(ref);
            if (Files.isRegularFile(loose)) {
                return shorten(Files.readString(loose, StandardCharsets.UTF_8).trim());
            }
            Path packed = git.resolve("packed-refs");
            if (Files.isRegularFile(packed)) {
                for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
                    if (line.endsWith(" " + ref)) {
                        return shorten(line.substring(0, line.indexOf(' ')));
                    }
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // no commit to show
        }
        return "";
    }

    private static String shorten(String hash) {
        return hash.matches("[0-9a-f]{7,64}") ? hash.substring(0, 7) : "";
    }
}

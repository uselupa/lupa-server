package dev.lupa.server.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;

/**
 * Plain files with one JSON object per line. Good enough for a single server, readable with any
 * text tool, and easy to replace with a database later: nothing outside this package touches files.
 * They hold captured values, password hashes and who did what, so only the user the server runs as may read them.
 */
public final class JsonLines {

    private final Path file;

    public JsonLines(Path file) {
        this.file = file;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            if (Files.exists(file)) {
                ownerOnly(file); // written by a version that left it readable for everybody
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Makes a file readable and writable for its owner alone. A file system without such permissions is left as it is. */
    public static void ownerOnly(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException notPosixOrNotOurs) {
            // Windows, or a file that belongs to somebody else: the server works all the same
        }
    }

    /** An empty file that nobody else can open, not even in the moment before the first line is in it. */
    private static void prepare(Path file) throws IOException {
        if (Files.exists(file)) {
            return;
        }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException notPosix) {
            Files.createFile(file);
        }
    }

    public synchronized void append(Map<String, Object> record) {
        try {
            prepare(file);
            Files.writeString(file, Json.write(record) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Replaces the whole file, through a temporary file so that a crash cannot leave it half written. */
    public synchronized void replace(List<Map<String, Object>> records) {
        StringBuilder text = new StringBuilder();
        for (Map<String, Object> record : records) {
            text.append(Json.write(record)).append('\n');
        }
        try {
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.deleteIfExists(temporary);
            prepare(temporary);
            Files.writeString(temporary, text.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Drops the oldest lines so that at most {@code keep} remain. Does nothing if the file is within that. */
    public synchronized void trim(int keep) {
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.size() <= keep) {
                return;
            }
            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.deleteIfExists(temporary);
            prepare(temporary);
            Files.write(temporary, lines.subList(lines.size() - keep, lines.size()), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** The last {@code limit} records. Lines that cannot be read, such as one cut short by a crash, are skipped. */
    public synchronized List<Map<String, Object>> tail(int limit) {
        List<Map<String, Object>> records = new ArrayList<>();
        if (!Files.exists(file)) {
            return records;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.max(0, lines.size() - limit), lines.size())) {
                try {
                    records.add(Json.parseObject(line));
                } catch (IllegalArgumentException damaged) {
                    // skip
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return records;
    }
}

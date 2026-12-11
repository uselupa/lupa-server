package dev.lupa.server.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;

/**
 * Plain files with one JSON object per line. Good enough for a single server, readable with any
 * text tool, and easy to replace with a database later: nothing outside this package touches files.
 */
public final class JsonLines {

    private final Path file;

    public JsonLines(Path file) {
        this.file = file;
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public synchronized void append(Map<String, Object> record) {
        try {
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

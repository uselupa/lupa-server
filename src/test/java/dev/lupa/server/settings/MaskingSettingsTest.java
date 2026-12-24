package dev.lupa.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

class MaskingSettingsTest {

    @TempDir
    Path folder;
    private MaskingSettings rules;

    @BeforeEach
    void hideTwoNames() {
        rules = new MaskingSettings(new JsonLines(folder.resolve("masking.jsonl")));
        rules.update(Json.parseObject("{\"names\":[\"customerId\",\"total\"],\"bodyNames\":[\"iban\"],\"showOnly\":[]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"name\":[\"x\"]}", "{\"names\":[\"x\"],\"bodyName\":[\"y\"]}", "{\"names\":\"x\"}", "{\"names\":null}", "{\"shapes\":{}}"})
    void aMistakeChangesNothing(String request) {
        long version = rules.version();
        assertThrows(IllegalArgumentException.class, () -> rules.update(Json.parseObject(request)));
        assertEquals(List.of("customerId", "total"), rules.get().get("names"));
        assertEquals(version, rules.version());
    }

    @Test
    void aListThatIsLeftOutStaysAndAnEmptyOneClears() {
        rules.update(Json.parseObject("{\"names\":[]}"));
        assertEquals(List.of(), rules.get().get("names"));
        assertEquals(List.of("iban"), rules.get().get("bodyNames"));
    }

    @Test
    void whatWasReadCanBeSentBack() {
        java.util.Map<String, Object> read = rules.get();
        read.put("defaults", rules.defaultRules());
        rules.update(read);
        assertEquals(List.of("customerId", "total"), rules.get().get("names"));
    }
}

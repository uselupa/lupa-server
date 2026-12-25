package dev.lupa.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void onlyAgentsAreToldThatHidingByShapeIsOff() {
        assertFalse(rules.get().containsKey("shapes"));
        assertFalse(rules.defaultRules().containsKey("shapes"));
        Object shapes = rules.forAgents().get("shapes");
        assertEquals(6, ((java.util.Map<?, ?>) shapes).size());
        assertFalse(((java.util.Map<?, ?>) shapes).containsValue(Boolean.TRUE));
    }

    @Test
    void theFileOfAnOlderVersionIsRead() throws java.io.IOException {
        Path old = folder.resolve("old.jsonl");
        java.nio.file.Files.writeString(old, "{\"version\":7,\"names\":[\"salary\"],\"bodyNames\":[],\"shapes\":{\"email\":true},\"showOnly\":[]}\n");
        MaskingSettings read = new MaskingSettings(new JsonLines(old));
        assertEquals(List.of("salary"), read.get().get("names"));
        assertEquals(7, read.version());
        assertFalse(read.get().containsKey("shapes"));
    }

    @Test
    void theHistorySaysWhichNamesChanged() {
        var before = rules.get();
        rules.update(Json.object("names", List.of("customerId", "token")));
        var first = rules.get();
        assertEquals("hides token; stopped hiding total", MaskingSettings.difference(before, first));
        var second = rules.update(Json.object("names", List.of("token"), "bodyNames", List.of("vat")));
        String said = MaskingSettings.difference(first, second);
        assertTrue(said.contains("stopped hiding customerId"), said);
        assertTrue(said.contains("hides vat in bodies"), said);
        assertEquals("saved without a change", MaskingSettings.difference(second, second));
    }

    @Test
    void whatWasReadCanBeSentBack() {
        java.util.Map<String, Object> read = rules.get();
        read.put("defaults", rules.defaultRules());
        rules.update(read);
        assertEquals(List.of("customerId", "total"), rules.get().get("names"));
    }
}

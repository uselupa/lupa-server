package dev.lupa.server.discover;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.protocol.Json;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiscoveryTest {
    @TempDir
    Path folder;

    @Test
    void aProgramIsNamedByItsJarOrMainClassAndItsArgumentsAreDropped() {
        assertEquals("orders-1.4.2", Discovery.name("/opt/app/orders-1.4.2.jar --spring.datasource.password=hunter2"));
        assertEquals("OrderApplication", Discovery.name("com.shop.OrderApplication --token=abc"));
        assertEquals("DemoApp", Discovery.name("demo.DemoApp"));
        assertEquals("", Discovery.name(""));
        assertEquals("", Discovery.name(null));
    }

    @Test
    void theEditorAndBuildToolsAreNotOfferedAsApplications() {
        for (String tool : java.util.List.of("com.intellij.idea.Main", "org.jetbrains.jps.cmdline.Launcher", "org.gradle.launcher.daemon.bootstrap.GradleDaemon",
                "org.jetbrains.kotlin.daemon.KotlinCompileDaemon", "org.apache.maven.wrapper.MavenWrapperMain", "org.jetbrains.idea.maven.server.RemoteMavenServer36",
                "/Users/a/.gradle/wrapper/dists/gradle-8.14/lib/gradle-launcher.jar", "org.eclipse.jdt.ls.core.internal.Main")) {
            assertTrue(Discovery.tooling(tool), tool);
        }
        for (String application : java.util.List.of("com.booksy.BooksyApplication", "demo.DemoApp", "/opt/app/orders-1.4.2.jar", "target/booksy-backend-0.0.1-SNAPSHOT.jar")) {
            assertFalse(Discovery.tooling(application), application);
        }
    }

    @Test
    void theSuggestedNameIsOneTheServerAccepts() {
        assertEquals("orders", Discovery.suggested("orders-1.4.2"));
        assertEquals("orders", Discovery.suggested("orders-1.4.2-SNAPSHOT"));
        assertEquals("order", Discovery.suggested("OrderApplication"));
        assertEquals("demo", Discovery.suggested("DemoApp"));
        assertEquals("booksy-backend", Discovery.suggested("booksy-backend-0.0.1-SNAPSHOT"));
        assertEquals("app", Discovery.suggested("app"));
        assertEquals("my-service", Discovery.suggested("my service"));
    }

    @Test
    void whenItIsOffNothingIsListedAndNothingIsConnected() {
        Discovery off = new Discovery(false, folder, "http://127.0.0.1:7400", "key");
        Map<String, Object> found = off.list(Set.of());
        assertFalse((Boolean) found.get("enabled"));
        assertTrue(Json.list(found, "processes").isEmpty());
        assertNotNull(off.connect(ProcessHandle.current().pid(), "orders"));
    }

    @Test
    void theServerNeverOffersItself() {
        Discovery on = new Discovery(true, folder, "http://127.0.0.1:7400", "key");
        long self = ProcessHandle.current().pid();
        for (Object process : Json.list(on.list(Set.of()), "processes")) {
            assertFalse(Json.number((Map<String, Object>) process, "pid", -1) == self);
        }
    }
}

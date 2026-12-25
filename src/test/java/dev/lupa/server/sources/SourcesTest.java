package dev.lupa.server.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourcesTest {
    @TempDir
    Path root;

    private void file(String path, String text) throws Exception {
        Path target = root.resolve(path);
        Files.createDirectories(target.getParent());
        Files.writeString(target, text);
    }

    @Test
    void findsJavaClassesByPackageAndPythonModulesByPath() throws Exception {
        file("service/src/main/java/shop/OrderService.java", "package shop;\nclass OrderService {}\n");
        file("other/src/main/java/billing/OrderService.java", "package billing;\n");
        file("py/shop/orders.py", "def price():\n    return 1\n");
        file("py/shop/__init__.py", "# package\n");
        Sources sources = new Sources(root.toString());
        assertTrue(sources.configured());
        Sources.Found java = sources.find("shop.OrderService");
        assertNotNull(java);
        assertEquals("package shop;", java.lines.get(0));
        assertEquals("package billing;", sources.find("billing.OrderService").lines.get(0));
        assertEquals("def price():", sources.find("shop.orders").lines.get(0));
        assertEquals("# package", sources.find("shop").lines.get(0));
        assertEquals("package shop;", sources.find("shop.OrderService$Inner").lines.get(0), "a nested class lives in its outer class's file");
    }

    @Test
    void whatIsNotThereIsNotFound() throws Exception {
        file("src/shop/OrderService.java", "package shop;\n");
        Sources sources = new Sources(root.toString());
        assertNull(sources.find("shop.Missing"));
        assertNull(sources.find("OrderService.java"));
        assertNull(sources.find("../../etc/passwd"));
        assertFalse(new Sources("").configured());
        assertNull(new Sources("").find("shop.OrderService"));
    }

    @Test
    void aFileAddedLaterIsFound() throws Exception {
        file("src/shop/OrderService.java", "package shop;\n");
        Sources sources = new Sources(root.toString());
        assertNull(sources.find("shop.m_new"));
        file("src/shop/m_new.py", "x = 1\n");
        Thread.sleep(2100);
        assertNotNull(sources.find("shop.m_new"));
    }

    @Test
    void readsTheCommitOfTheCheckout() throws Exception {
        file("src/shop/OrderService.java", "package shop;\n");
        file(".git/HEAD", "ref: refs/heads/main\n");
        file(".git/refs/heads/main", "0a7bfc6d2e4f8a9b1c3d5e7f9a0b2c4d6e8f0a1b\n");
        assertEquals("0a7bfc6", new Sources(root.toString()).find("shop.OrderService").commit);
    }
}

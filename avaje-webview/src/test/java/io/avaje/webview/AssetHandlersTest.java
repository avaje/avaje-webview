package io.avaje.webview;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import module java.base;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.avaje.webview.assets.AssetHandler;
import io.avaje.webview.assets.AssetRequest;
import io.avaje.webview.assets.ClassResourceLoader;

class AssetHandlersTest {

  private static AssetRequest get(String url) {
    return new AssetRequest("GET", URI.create(url));
  }

  @Test
  void contentTypes() {
    assertEquals("text/html; charset=utf-8", AssetHandler.contentType("index.html"));
    assertEquals("text/javascript; charset=utf-8", AssetHandler.contentType("/a/b.MJS"));
    assertEquals("image/png", AssetHandler.contentType("logo.png"));
    assertEquals("application/octet-stream", AssetHandler.contentType("README"));
    assertEquals("application/octet-stream", AssetHandler.contentType("dir.d/file"));
  }

  @Test
  void requestPathIsTheSameForEveryOriginForm() {
    assertEquals("/x/y.js", get("app://localhost/x/y.js").path());
    assertEquals("/x/y.js", get("http://app.localhost/x/y.js?v=1").path());
    assertEquals("/", get("app://localhost").path());
    assertEquals("/a b", get("app://localhost/a%20b").path());
  }

  @Test
  void directoryServesFilesAndIndex(@TempDir Path root) throws Exception {
    Files.writeString(root.resolve("index.html"), "home");
    Files.createDirectories(root.resolve("sub"));
    Files.writeString(root.resolve("sub/index.html"), "sub");
    final var handler = AssetHandler.directory(root);

    final var home = handler.handle(get("app://localhost/"));
    assertArrayEquals("home".getBytes(StandardCharsets.UTF_8), home.body());
    assertEquals("text/html; charset=utf-8", home.contentType());
    assertArrayEquals(
        "sub".getBytes(StandardCharsets.UTF_8), handler.handle(get("app://localhost/sub/")).body());
    assertNull(handler.handle(get("app://localhost/nope.html")));
    assertNull(handler.handle(get("app://localhost/sub")));
  }

  @Test
  void directoryStaysInsideRoot(@TempDir Path parent) throws Exception {
    final var root = Files.createDirectories(parent.resolve("root"));
    Files.writeString(parent.resolve("secret.txt"), "secret");
    final var handler = AssetHandler.directory(root);
    assertNull(handler.handle(get("app://localhost/../secret.txt")));
    assertNull(handler.handle(get("app://localhost/%2E%2E/secret.txt")));
    assertNull(handler.handle(get("app://localhost/a/../../secret.txt")));
  }

  @Test
  void classpathServesResources() throws Exception {
    final var handler = AssetHandler.classpath(ClassResourceLoader.fromClass(getClass()), "/");
    final var page = handler.handle(get("app://localhost/test-page.html"));
    assertEquals(200, page.status());
    assertEquals("text/html; charset=utf-8", page.contentType());
    assertNull(handler.handle(get("app://localhost/../test-page.html")));
    assertNull(handler.handle(get("app://localhost/missing.html")));
    // A package folder on the exploded test classpath, not a file.
    assertNull(handler.handle(get("app://localhost/io")));
  }

  @Test
  void resourceLoaderFallsBackToTheClassLoaders() {
    // String's module has no such resource, so these come from the class loaders.
    final var loader = ClassResourceLoader.fromClass(String.class);
    assertNotNull(loader.loadResource("test-page.html"));
    assertNotNull(loader.loadResource("/test-page.html"));
    assertNull(loader.loadResource("/missing.html"));
  }
}

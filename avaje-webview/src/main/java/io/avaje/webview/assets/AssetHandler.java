package io.avaje.webview.assets;

import module java.base;

import module org.jspecify;

import io.avaje.webview.Webview;
import io.avaje.webview.assets.AssetHandlers.ClasspathHandler;
import io.avaje.webview.assets.AssetHandlers.DirectoryHandler;

/**
 * Serves the app's own files to the page without a local HTTP server. Register one with {@link
 * Webview.Builder#assets(String, AssetHandler)}.
 *
 * <p>The handler runs on the UI thread, so it should answer quickly
 *
 * {@snippet :
 * Webview.builder()
 *     .assets("app", AssetHandler.classpath("/web"))
 *     .navigate("app://localhost/index.html")
 *     .build()
 *     .run();
 * }
 */
@FunctionalInterface
public interface AssetHandler {

  /**
   * Answers one request.
   *
   * @param request what the page asked for
   * @return the response, or {@code null} for {@code 404 Not Found}
   * @throws IOException if the asset couldn't be read, which the page sees as {@code 500}
   */
  @Nullable AssetResponse handle(AssetRequest request) throws IOException;

  /**
   * Serves classpath resources under {@code root}. A request for {@code /} or any path ending in
   * {@code /} serves its {@code index.html}.
   *
   * <p>On the module path this only finds resources outside any package, or in packages their
   * module opens. Use {@link #classpath(Class, String)} with a class of your own to reach the rest.
   *
   * @param root the resource folder, such as {@code "/web"}
   * @return the handler
   */
  static AssetHandler classpath(String root) {
    return classpath(AssetHandler.class, root);
  }

  /**
   * Serves resources under {@code root}, looked up through {@code anchor}. On the module path that
   * finds them in the anchor's own module, packages it doesn't open included. Resources it can't
   * find are then looked for through the system and the thread context class loaders. A request
   * for {@code /} or any path ending in {@code /} serves its {@code index.html}.
   *
   * {@snippet :
   * AssetHandler.classpath(MyApp.class, "/web")
   * }
   *
   * @param anchor a class in the module or jar that holds the resources
   * @param root the resource folder, such as {@code "/web"}
   * @return the handler
   */
  static AssetHandler classpath(Class<?> anchor, String root) {
    return new ClasspathHandler(anchor, root);
  }

  /**
   * Serves files under a directory. A request for {@code /} or any path ending in {@code /} serves
   * its {@code index.html}. Requests can't reach outside {@code root}.
   *
   * @param root the directory to serve
   * @return the handler
   */
  static AssetHandler directory(Path root) {
    return new DirectoryHandler(root);
  }

  /**
   * Guesses a {@code Content-Type} from a file name's extension, with {@code "; charset=utf-8"} on
   * text types.
   *
   * @param fileName a file name or path, such as {@code "app.js"}
   * @return the content type, or {@code "application/octet-stream"} for an unknown extension
   */
  static String contentType(String fileName) {
    return AssetHandlers.contentType(fileName);
  }
}

package io.avaje.webview.assets;

import module java.base;

import module org.jspecify;

/**
 * Serves the app's own files to the page without a local HTTP server. Register one with {@link
 * Webview.Builder#assets(String, AssetHandler)}.
 *
 * <p>The handler runs on the UI thread, so it should answer quickly
 *
 * {@snippet :
 * Webview.builder()
 *     .assets("app", AssetHandler.classpath("/web"))
 *     .navigate(Webview.assetUrl("app", "/index.html"))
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
   * module opens. Use {@link #classpath(ClassResourceLoader, String)} with {@link
   * ClassResourceLoader#fromClass(Class)} on a class of your own to reach the rest.
   *
   * @param root the resource folder, such as {@code "/web"}
   * @return the handler
   */
  static AssetHandler classpath(String root) {
    return classpath(ClassResourceLoader.fromClass(AssetHandler.class), root);
  }

  /**
   * Serves resources under {@code root} through the given loader. A request for {@code /} or any
   * path ending in {@code /} serves its {@code index.html}.
   *
   * {@snippet :
   * AssetHandler.classpath(ClassResourceLoader.fromClass(MyApp.class), "/web")
   * }
   *
   * @param loader finds the resources
   * @param root the resource folder, such as {@code "/web"}
   * @return the handler
   */
  static AssetHandler classpath(ClassResourceLoader loader, String root) {
    return new AssetHandlers.ClasspathHandler(loader, root);
  }

  /**
   * Serves files under a directory. A request for {@code /} or any path ending in {@code /} serves
   * its {@code index.html}. Requests can't reach outside {@code root}.
   *
   * @param root the directory to serve
   * @return the handler
   */
  static AssetHandler directory(Path root) {
    return new AssetHandlers.DirectoryHandler(root);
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

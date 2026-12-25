package io.avaje.webview.assets;

import module java.base;

import io.avaje.webview.Webview;

/**
 * A request the page made for a URL under a scheme registered with {@link
 * Webview.Builder#assets(String, AssetHandler)}.
 *
 * @param method the HTTP method, such as {@code "GET"}
 * @param uri the full URL the page asked for, such as {@code app://localhost/index.html}
 */
public record AssetRequest(String method, URI uri) {

  /**
   * @return the path, such as {@code "/index.html"}, or {@code "/"} for the root
   */
  public String path() {
    final var path = uri.getPath();
    return path == null || path.isEmpty() ? "/" : path;
  }
}

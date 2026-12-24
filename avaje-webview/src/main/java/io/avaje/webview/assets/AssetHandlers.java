package io.avaje.webview.assets;

import static java.util.Map.entry;

import module java.base;

import module org.jspecify;

/** The {@link AssetHandler} implementations behind its static factories. */
final class AssetHandlers {

  private static final String INDEX = "index.html";

  private static final String OCTET_STREAM = "application/octet-stream";

  private static final Map<String, String> TYPES =
      Map.ofEntries(
          entry("html", "text/html; charset=utf-8"),
          entry("htm", "text/html; charset=utf-8"),
          entry("css", "text/css; charset=utf-8"),
          entry("js", "text/javascript; charset=utf-8"),
          entry("mjs", "text/javascript; charset=utf-8"),
          entry("json", "application/json; charset=utf-8"),
          entry("map", "application/json; charset=utf-8"),
          entry("webmanifest", "application/manifest+json; charset=utf-8"),
          entry("txt", "text/plain; charset=utf-8"),
          entry("csv", "text/csv; charset=utf-8"),
          entry("xml", "application/xml; charset=utf-8"),
          entry("svg", "image/svg+xml; charset=utf-8"),
          entry("png", "image/png"),
          entry("jpg", "image/jpeg"),
          entry("jpeg", "image/jpeg"),
          entry("gif", "image/gif"),
          entry("webp", "image/webp"),
          entry("avif", "image/avif"),
          entry("ico", "image/x-icon"),
          entry("bmp", "image/bmp"),
          entry("woff", "font/woff"),
          entry("woff2", "font/woff2"),
          entry("ttf", "font/ttf"),
          entry("otf", "font/otf"),
          entry("wasm", "application/wasm"),
          entry("pdf", "application/pdf"),
          entry("mp3", "audio/mpeg"),
          entry("ogg", "audio/ogg"),
          entry("wav", "audio/wav"),
          entry("mp4", "video/mp4"),
          entry("webm", "video/webm"));

  private AssetHandlers() {}

  static String contentType(String fileName) {
    final var dot = fileName.lastIndexOf('.');
    if (dot < 0 || dot < fileName.lastIndexOf('/')) {
      return OCTET_STREAM;
    }
    return TYPES.getOrDefault(fileName.substring(dot + 1).toLowerCase(Locale.ROOT), OCTET_STREAM);
  }

  /**
   * Turns a request path into a relative file path, adding {@code index.html} to a folder.
   *
   * @return the relative path, or {@code null} if it would climb out of the root
   */
  static @Nullable String relativePath(String requestPath) {
    var path = requestPath;
    if (path.endsWith("/")) {
      path += INDEX;
    }
    while (path.startsWith("/")) {
      path = path.substring(1);
    }
    for (final var segment : path.split("/", -1)) {
      if ("..".equals(segment) || segment.contains("\\") || segment.contains("\0")) {
        return null;
      }
    }
    return path;
  }

  record ClasspathHandler(Class<?> anchor, String root) implements AssetHandler {

    ClasspathHandler {
      Objects.requireNonNull(anchor);
      var trimmed = root;
      while (trimmed.startsWith("/")) {
        trimmed = trimmed.substring(1);
      }
      while (trimmed.endsWith("/")) {
        trimmed = trimmed.substring(0, trimmed.length() - 1);
      }
      root = trimmed;
    }

    @Override
    public @Nullable AssetResponse handle(AssetRequest request) throws IOException {
      final var relative = relativePath(request.path());
      if (relative == null) {
        return null;
      }
      final var url = find(root.isEmpty() ? relative : root + "/" + relative);
      if (url == null || isDirectory(url)) {
        return null;
      }
      try (var in = url.openStream()) {
        return AssetResponse.ok(in.readAllBytes(), contentType(relative));
      }
    }

    private @Nullable URL find(String name) {
      final var url = anchor.getResource("/" + name);
      if (url != null) {
        return url;
      }
      final var system = ClassLoader.getSystemResource(name);
      if (system != null) {
        return system;
      }
      final var context = Thread.currentThread().getContextClassLoader();
      return context == null ? null : context.getResource(name);
    }

    private static boolean isDirectory(URL url) {
      if (!"file".equals(url.getProtocol())) {
        return false;
      }
      try {
        return Files.isDirectory(Path.of(url.toURI()));
      } catch (final URISyntaxException | IllegalArgumentException e) {
        return false;
      }
    }
  }

  record DirectoryHandler(Path root) implements AssetHandler {

    DirectoryHandler {
      root = root.toAbsolutePath().normalize();
    }

    @Override
    public @Nullable AssetResponse handle(AssetRequest request) throws IOException {
      final var relative = relativePath(request.path());
      if (relative == null) {
        return null;
      }
      final var file = root.resolve(relative).normalize();
      if (!file.startsWith(root) || !Files.isRegularFile(file)) {
        return null;
      }
      return AssetResponse.ok(Files.readAllBytes(file), contentType(relative));
    }
  }
}

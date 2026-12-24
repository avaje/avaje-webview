package io.avaje.webview.assets;

import static java.util.Map.entry;

import module java.base;

import module org.jspecify;

/** The {@link AssetHandler} implementations behind its static factories. */
final class AssetHandlers {

  private static final String INDEX = "index.html";

  private static final Map<String, String> TYPES =
      Map.ofEntries(
          entry("html", "text/html"),
          entry("htm", "text/html"),
          entry("css", "text/css"),
          entry("js", "text/javascript"),
          entry("mjs", "text/javascript"),
          entry("json", "application/json"),
          entry("map", "application/json"),
          entry("webmanifest", "application/manifest+json"),
          entry("txt", "text/plain"),
          entry("csv", "text/csv"),
          entry("xml", "application/xml"),
          entry("svg", "image/svg+xml"),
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
      return "application/octet-stream";
    }
    final var type = TYPES.get(fileName.substring(dot + 1).toLowerCase(Locale.ROOT));
    if (type == null) {
      return "application/octet-stream";
    }
    if (type.startsWith("text/")
        || "application/json".equals(type)
        || "application/manifest+json".equals(type)
        || "application/xml".equals(type)
        || "image/svg+xml".equals(type)) {
      return type + "; charset=utf-8";
    }
    return type;
  }

  /**
   * Turns a request path into a relative file path, adding {@code index.html} to a folder.
   *
   * @return the relative path, or {@code null} if it would climb out of the root
   */
  static @Nullable String relativePath(String requestPath) {
    var path = requestPath;
    if (path.isEmpty() || path.endsWith("/")) {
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

  record ClasspathHandler(ClassResourceLoader loader, String root) implements AssetHandler {

    ClasspathHandler {
      Objects.requireNonNull(loader);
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
      final var url = loader.loadResource(root.isEmpty() ? relative : root + "/" + relative);
      if (url == null || isDirectory(url)) {
        return null;
      }
      try (var in = url.openStream()) {
        return AssetResponse.ok(in.readAllBytes(), contentType(relative));
      }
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

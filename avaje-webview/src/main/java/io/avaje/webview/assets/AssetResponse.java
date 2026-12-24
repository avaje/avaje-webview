package io.avaje.webview.assets;

import module java.base;

/**
 * What an {@link AssetHandler} sends back to the page.
 *
 * @param status the HTTP status code
 * @param contentType the {@code Content-Type}, such as {@code "text/html; charset=utf-8"}
 * @param body the response body
 * @param headers extra response headers. {@code Content-Type} and {@code Content-Length} are filled
 *     in from the other components
 */
public record AssetResponse(
    int status, String contentType, byte[] body, Map<String, String> headers) {

  private static final byte[] NO_BODY = {};

  /** Copies {@code headers}, so the response can't change after it is made. */
  public AssetResponse {
    headers = Map.copyOf(headers);
  }

  /**
   * A {@code 200 OK} response.
   *
   * @param body the response body
   * @param contentType the {@code Content-Type} of {@code body}
   * @return the response
   */
  public static AssetResponse ok(byte[] body, String contentType) {
    return new AssetResponse(200, contentType, body, Map.of());
  }

  /**
   * A {@code 200 OK} response with a UTF-8 text body.
   *
   * @param body the response text
   * @param contentType the media type, such as {@code "text/html"}; {@code "; charset=utf-8"} is
   *     added to it
   * @return the response
   */
  public static AssetResponse ok(String body, String contentType) {
    return ok(body.getBytes(StandardCharsets.UTF_8), contentType + "; charset=utf-8");
  }

  /**
   * A {@code 404 Not Found} response with an empty body.
   *
   * @return the response
   */
  public static AssetResponse notFound() {
    return status(404);
  }

  /**
   * A response with the given status and an empty body.
   *
   * @param status the HTTP status code
   * @return the response
   */
  public static AssetResponse status(int status) {
    return new AssetResponse(status, "text/plain", NO_BODY, Map.of());
  }

  /**
   * Returns a copy of this response with one more header.
   *
   * @param name the header name, such as {@code "Cache-Control"}
   * @param value the header value
   * @return the new response
   */
  public AssetResponse withHeader(String name, String value) {
    final var copy = new LinkedHashMap<>(headers);
    copy.put(name, value);
    return new AssetResponse(status, contentType, body, copy);
  }

  /** The standard reason phrase for {@link #status()} */
  public String reasonPhrase() {
    return switch (status) {
      case 200 -> "OK";
      case 204 -> "No Content";
      case 206 -> "Partial Content";
      case 301 -> "Moved Permanently";
      case 302 -> "Found";
      case 304 -> "Not Modified";
      case 400 -> "Bad Request";
      case 403 -> "Forbidden";
      case 404 -> "Not Found";
      case 405 -> "Method Not Allowed";
      case 500 -> "Internal Server Error";
      default -> "Status " + status;
    };
  }
}

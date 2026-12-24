package io.avaje.webview.windows;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import module java.base;

import io.avaje.webview.assets.AssetResponse;

final class WinAssets {

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  private final MemorySegment environment;
  private final MethodHandle createResponse;
  private final BiFunction<String, String, AssetResponse> server;

  /**
   * @param environment the {@code ICoreWebView2Environment*}, which must outlive this object
   * @param server answers a request from its HTTP method and URL
   */
  WinAssets(MemorySegment environment, BiFunction<String, String, AssetResponse> server) {
    this.environment = environment;
    this.server = server;
    // vtable[4] is ICoreWebView2Environment::CreateWebResourceResponse
    this.createResponse =
        Win32.resolve(
            environment,
            4,
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
  }

  /**
   * {@code ICoreWebView2WebResourceRequestedEventHandler::Invoke}. Answers straight away, so no
   * deferral is needed.
   */
  @SuppressWarnings("unused")
  int onRequested(MemorySegment self, MemorySegment sender, MemorySegment args) {
    try (var a = Arena.ofConfined()) {
      // ICoreWebView2WebResourceRequestedEventArgs: vtable[3] get_Request, vtable[5] put_Response
      final var pRequest = a.allocate(ADDRESS);
      Win32.check(Win32.callWithPointer(args, 3, pRequest), "get_Request");
      final var request = pRequest.get(ADDRESS, 0);
      final String url;
      final String method;
      try {
        // ICoreWebView2WebResourceRequest: vtable[3] get_Uri, vtable[5] get_Method
        url = Win32.comString(request, 3);
        method = Win32.comString(request, 5);
      } finally {
        Win32.release(request);
      }
      respond(a, args, server.apply(method, url));
    } catch (final Throwable t) {
      log.log(ERROR, "Asset request failed", t);
    }
    return 0;
  }

  private void respond(Arena a, MemorySegment args, AssetResponse response) throws Throwable {
    final var body = response.body();
    final var headers =
        new StringBuilder("Content-Type: ")
            .append(response.contentType())
            .append("\r\nContent-Length: ")
            .append(body.length);
    response
        .headers()
        .forEach((name, value) -> headers.append("\r\n").append(name).append(": ").append(value));

    var stream = MemorySegment.NULL;
    var nativeResponse = MemorySegment.NULL;
    try {
      if (body.length > 0) {
        stream =
            (MemorySegment)
                Win32.SHCreateMemStream.invokeExact(a.allocateFrom(JAVA_BYTE, body), body.length);
        if (stream.address() == 0) {
          throw new IllegalStateException("SHCreateMemStream failed");
        }
      }
      final var pResponse = a.allocate(ADDRESS);
      Win32.check(
          (int)
              createResponse.invokeExact(
                  environment,
                  stream,
                  response.status(),
                  a.allocateFrom(reasonPhrase(response.status()), StandardCharsets.UTF_16LE),
                  a.allocateFrom(headers.toString(), StandardCharsets.UTF_16LE),
                  pResponse),
          "CreateWebResourceResponse");
      nativeResponse = pResponse.get(ADDRESS, 0);
      Win32.check(Win32.callWithPointer(args, 5, nativeResponse), "put_Response");
    } finally {
      // The event args and the response hold references of their own.
      Win32.release(nativeResponse);
      Win32.release(stream);
    }
  }

  /** The standard reason phrase for {@code status}, which WebView2 needs spelled out. */
  private static String reasonPhrase(int status) {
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

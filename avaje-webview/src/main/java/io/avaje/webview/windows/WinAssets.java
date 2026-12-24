package io.avaje.webview.windows;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import module java.base;

import io.avaje.webview.assets.AssetResponse;

final class WinAssets {

  @FunctionalInterface
  interface Server {
    AssetResponse serve(String scheme, String method, String url);
  }

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  private static final FunctionDescriptor POINTER_ARG_DESC =
      FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS);

  private final MemorySegment environment;
  private final MethodHandle createResponse;
  private final Server server;

  /**
   * @param environment the {@code ICoreWebView2Environment*}, which must outlive this object
   * @param server answers the requests
   */
  WinAssets(MemorySegment environment, Server server) {
    this.environment = environment;
    this.server = server;
    // vtable[4] is ICoreWebView2Environment::CreateWebResourceResponse
    this.createResponse =
        Win32.resolve(
            environment,
            4,
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
  }

  /** The {@code AddWebResourceRequestedFilter} pattern matching every URL of {@code scheme}. */
  static String filter(String scheme) {
    return scheme + "://*";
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
      check(
          "get_Request",
          (int) Win32.resolve(args, 3, POINTER_ARG_DESC).invokeExact(args, pRequest));
      final var request = pRequest.get(ADDRESS, 0);
      final String url;
      final String method;
      try {
        // ICoreWebView2WebResourceRequest: vtable[3] get_Uri, vtable[5] get_Method
        url = getString(a, request, 3);
        method = getString(a, request, 5);
      } finally {
        Win32.release(request);
      }
      final var schemeEnd = url.indexOf(':');
      if (schemeEnd < 0) {
        return 0;
      }
      respond(
          a,
          args,
          server.serve(url.substring(0, schemeEnd), method.isEmpty() ? "GET" : method, url));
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
      check(
          "CreateWebResourceResponse",
          (int)
              createResponse.invokeExact(
                  environment,
                  stream,
                  response.status(),
                  a.allocateFrom(response.reasonPhrase(), StandardCharsets.UTF_16LE),
                  a.allocateFrom(headers.toString(), StandardCharsets.UTF_16LE),
                  pResponse));
      nativeResponse = pResponse.get(ADDRESS, 0);
      final var putResponse = Win32.resolve(args, 5, POINTER_ARG_DESC);
      check("put_Response", (int) putResponse.invokeExact(args, nativeResponse));
    } finally {
      // The event args and the response hold references of their own.
      Win32.release(nativeResponse);
      Win32.release(stream);
    }
  }

  private static String getString(Arena a, MemorySegment comObj, int idx) throws Throwable {
    final var pStr = a.allocate(ADDRESS);
    final var hr = (int) Win32.resolve(comObj, idx, POINTER_ARG_DESC).invokeExact(comObj, pStr);
    return Win32.takeComString(hr, pStr.get(ADDRESS, 0));
  }

  private static void check(String call, int hr) {
    if (hr != 0) {
      throw new IllegalStateException(call + " failed: 0x" + Integer.toHexString(hr));
    }
  }
}

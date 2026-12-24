package io.avaje.webview.linux;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import module java.base;

import io.avaje.webview.assets.AssetResponse;

/** Custom URI schemes and per-app network sessions for WebKitGTK 6.0. */
final class LinuxAssets {

  @FunctionalInterface
  interface Server {
    AssetResponse serve(String scheme, String method, String url);
  }

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  /** {@code SOUP_MESSAGE_HEADERS_RESPONSE} */
  private static final int SOUP_MESSAGE_HEADERS_RESPONSE = 1;

  private static final Linker LINKER = Linker.nativeLinker();

  private static final SymbolLookup LOOKUP =
      SymbolLookup.libraryLookup("libwebkitgtk-6.0.so.4", Arena.global())
          .or(SymbolLookup.libraryLookup("libsoup-3.0.so.0", Arena.global()))
          .or(SymbolLookup.libraryLookup("libgio-2.0.so.0", Arena.global()))
          .or(SymbolLookup.libraryLookup("libgobject-2.0.so.0", Arena.global()))
          .or(SymbolLookup.libraryLookup("libglib-2.0.so.0", Arena.global()));

  /** {@code webkit_web_view_get_type() -> GType} */
  private static final MethodHandle WEBKIT_WEB_VIEW_GET_TYPE =
      downcall("webkit_web_view_get_type", FunctionDescriptor.of(JAVA_LONG));

  /**
   * {@code g_object_new(GType type, const gchar* first_property_name, ...) -> gpointer}, fixed at
   * one pointer property and the {@code NULL} terminator.
   */
  private static final MethodHandle G_OBJECT_NEW_1 =
      LINKER.downcallHandle(
          find("g_object_new"),
          FunctionDescriptor.of(ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS),
          Linker.Option.firstVariadicArg(2));

  /** {@code webkit_network_session_new(const char* data_dir, const char* cache_dir)} */
  private static final MethodHandle WEBKIT_NETWORK_SESSION_NEW =
      downcall("webkit_network_session_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));

  /** {@code webkit_web_context_get_default() -> WebKitWebContext*}, borrowed. */
  private static final MethodHandle WEBKIT_WEB_CONTEXT_GET_DEFAULT =
      downcall("webkit_web_context_get_default", FunctionDescriptor.of(ADDRESS));

  /**
   * {@code webkit_web_context_register_uri_scheme(WebKitWebContext*, const gchar* scheme,
   * WebKitURISchemeRequestCallback, gpointer user_data, GDestroyNotify)}
   */
  private static final MethodHandle WEBKIT_WEB_CONTEXT_REGISTER_URI_SCHEME =
      downcall(
          "webkit_web_context_register_uri_scheme",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

  /** {@code webkit_web_context_get_security_manager(WebKitWebContext*)}, borrowed. */
  private static final MethodHandle WEBKIT_WEB_CONTEXT_GET_SECURITY_MANAGER =
      downcall("webkit_web_context_get_security_manager", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code webkit_security_manager_register_uri_scheme_as_secure(manager, scheme)} */
  private static final MethodHandle WEBKIT_SECURITY_MANAGER_REGISTER_SECURE =
      downcall(
          "webkit_security_manager_register_uri_scheme_as_secure",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

  /** {@code webkit_security_manager_register_uri_scheme_as_cors_enabled(manager, scheme)} */
  private static final MethodHandle WEBKIT_SECURITY_MANAGER_REGISTER_CORS =
      downcall(
          "webkit_security_manager_register_uri_scheme_as_cors_enabled",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_request_get_uri(request) -> const gchar*} */
  private static final MethodHandle REQUEST_GET_URI =
      downcall("webkit_uri_scheme_request_get_uri", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_request_get_scheme(request) -> const gchar*} */
  private static final MethodHandle REQUEST_GET_SCHEME =
      downcall("webkit_uri_scheme_request_get_scheme", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_request_get_http_method(request) -> const gchar*} */
  private static final MethodHandle REQUEST_GET_HTTP_METHOD =
      downcall(
          "webkit_uri_scheme_request_get_http_method", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_request_get_web_view(request) -> WebKitWebView*}, borrowed. */
  private static final MethodHandle REQUEST_GET_WEB_VIEW =
      downcall("webkit_uri_scheme_request_get_web_view", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_request_finish_with_response(request, response)} */
  private static final MethodHandle REQUEST_FINISH_WITH_RESPONSE =
      downcall(
          "webkit_uri_scheme_request_finish_with_response",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

  /** {@code webkit_uri_scheme_response_new(GInputStream*, gint64 length)} */
  private static final MethodHandle RESPONSE_NEW =
      downcall(
          "webkit_uri_scheme_response_new", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));

  /** {@code webkit_uri_scheme_response_set_status(response, guint status, const gchar* reason)} */
  private static final MethodHandle RESPONSE_SET_STATUS =
      downcall(
          "webkit_uri_scheme_response_set_status",
          FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, ADDRESS));

  /** {@code webkit_uri_scheme_response_set_content_type(response, const gchar*)} */
  private static final MethodHandle RESPONSE_SET_CONTENT_TYPE =
      downcall(
          "webkit_uri_scheme_response_set_content_type",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

  /**
   * {@code webkit_uri_scheme_response_set_http_headers(response, SoupMessageHeaders*)}, which takes
   * ownership of the headers.
   */
  private static final MethodHandle RESPONSE_SET_HTTP_HEADERS =
      downcall(
          "webkit_uri_scheme_response_set_http_headers",
          FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

  /** {@code soup_message_headers_new(SoupMessageHeadersType) -> SoupMessageHeaders*} */
  private static final MethodHandle SOUP_MESSAGE_HEADERS_NEW =
      downcall("soup_message_headers_new", FunctionDescriptor.of(ADDRESS, JAVA_INT));

  /** {@code soup_message_headers_append(SoupMessageHeaders*, const char* name, const char* v)} */
  private static final MethodHandle SOUP_MESSAGE_HEADERS_APPEND =
      downcall("soup_message_headers_append", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS));

  /** {@code g_bytes_new(gconstpointer data, gsize size) -> GBytes*}, which copies the data. */
  private static final MethodHandle G_BYTES_NEW =
      downcall("g_bytes_new", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));

  /** {@code g_bytes_unref(GBytes*)} */
  private static final MethodHandle G_BYTES_UNREF =
      downcall("g_bytes_unref", FunctionDescriptor.ofVoid(ADDRESS));

  /** {@code g_memory_input_stream_new_from_bytes(GBytes*) -> GInputStream*} */
  private static final MethodHandle G_MEMORY_INPUT_STREAM_NEW_FROM_BYTES =
      downcall("g_memory_input_stream_new_from_bytes", FunctionDescriptor.of(ADDRESS, ADDRESS));

  /** {@code void(*)(WebKitURISchemeRequest* request, gpointer user_data)} */
  private static final FunctionDescriptor URI_SCHEME_REQUEST_CALLBACK_DESC =
      FunctionDescriptor.ofVoid(ADDRESS, ADDRESS);

  /** One callback for every scheme, which finds the window by the request's web view. */
  private static final MemorySegment SCHEME_STUB;

  /** Schemes registered on the default context, which can only be registered once. */
  private static final Set<String> registeredSchemes = new HashSet<>();

  /** One session per directory: two sessions on one directory would fight over its files. */
  private static final Map<Path, MemorySegment> sessions = new HashMap<>();

  /** The server for each live {@code WebKitWebView*}, by address. */
  private static final Map<Long, Server> servers = new ConcurrentHashMap<>();

  static {
    try {
      final var mh =
          MethodHandles.lookup()
              .findStatic(
                  LinuxAssets.class,
                  "onSchemeRequest",
                  MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class));
      SCHEME_STUB = LINKER.upcallStub(mh, URI_SCHEME_REQUEST_CALLBACK_DESC, Arena.global());
    } catch (NoSuchMethodException | IllegalAccessException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private LinuxAssets() {}

  private static MemorySegment find(String sym) {
    return LOOKUP
        .find(sym)
        .orElseThrow(() -> new UnsatisfiedLinkError("WebKitGTK symbol not found: " + sym));
  }

  private static MethodHandle downcall(String sym, FunctionDescriptor desc) {
    return LINKER.downcallHandle(find(sym), desc);
  }

  /**
   * Creates a {@code WebKitWebView} on the network session for {@code dataDirectory}, which keeps
   * cookies, storage and cache there instead of in the default session shared by every app.
   *
   * @return a floating {@code WebKitWebView*}, like {@code webkit_web_view_new()}
   */
  static MemorySegment webViewWithDataDirectory(Path dataDirectory) {
    try (var a = Arena.ofConfined()) {
      final var session = sessions.computeIfAbsent(dataDirectory, LinuxAssets::newSession);
      final var type = (long) WEBKIT_WEB_VIEW_GET_TYPE.invokeExact();
      return (MemorySegment)
          G_OBJECT_NEW_1.invokeExact(
              type, a.allocateFrom("network-session"), session, MemorySegment.NULL);
    } catch (final Throwable t) {
      throw new RuntimeException("Could not create a web view for " + dataDirectory, t);
    }
  }

  private static MemorySegment newSession(Path dataDirectory) {
    final var cache = dataDirectory.resolve("cache");
    try (var a = Arena.ofConfined()) {
      Files.createDirectories(cache);
      // Kept for the life of the process, so later windows on the same directory can share it.
      return (MemorySegment)
          WEBKIT_NETWORK_SESSION_NEW.invokeExact(
              a.allocateFrom(dataDirectory.toString()), a.allocateFrom(cache.toString()));
    } catch (final Throwable t) {
      throw new RuntimeException("Could not create a network session in " + dataDirectory, t);
    }
  }

  /**
   * Registers each scheme on the default web context, marked secure and CORS enabled, so pages on
   * it get a secure context and can {@code fetch} their own origin.
   */
  static void registerSchemes(Set<String> schemes) {
    try (var a = Arena.ofConfined()) {
      final var context = (MemorySegment) WEBKIT_WEB_CONTEXT_GET_DEFAULT.invokeExact();
      final var security =
          (MemorySegment) WEBKIT_WEB_CONTEXT_GET_SECURITY_MANAGER.invokeExact(context);
      for (final var scheme : schemes) {
        if (!registeredSchemes.add(scheme)) {
          continue;
        }
        final var name = a.allocateFrom(scheme);
        WEBKIT_WEB_CONTEXT_REGISTER_URI_SCHEME.invokeExact(
            context, name, SCHEME_STUB, MemorySegment.NULL, MemorySegment.NULL);
        WEBKIT_SECURITY_MANAGER_REGISTER_SECURE.invokeExact(security, name);
        WEBKIT_SECURITY_MANAGER_REGISTER_CORS.invokeExact(security, name);
      }
    } catch (final Throwable t) {
      throw new RuntimeException("Could not register asset schemes " + schemes, t);
    }
  }

  /** Sends requests from {@code webView} to {@code server} until {@link #detach}. */
  static void attach(MemorySegment webView, Server server) {
    servers.put(webView.address(), server);
  }

  static void detach(MemorySegment webView) {
    servers.remove(webView.address());
  }

  /** The {@code WebKitURISchemeRequestCallback} behind every registered scheme. */
  @SuppressWarnings("unused")
  private static void onSchemeRequest(MemorySegment request, MemorySegment userData) {
    try {
      final var webView = (MemorySegment) REQUEST_GET_WEB_VIEW.invokeExact(request);
      final var server = servers.get(webView.address());
      final var scheme = string((MemorySegment) REQUEST_GET_SCHEME.invokeExact(request));
      final var url = string((MemorySegment) REQUEST_GET_URI.invokeExact(request));
      final var method = string((MemorySegment) REQUEST_GET_HTTP_METHOD.invokeExact(request));
      final var response =
          server == null
              ? AssetResponse.notFound()
              : server.serve(scheme, method.isEmpty() ? "GET" : method, url);
      finish(request, response);
    } catch (final Throwable t) {
      log.log(ERROR, "Asset request failed", t);
    }
  }

  private static void finish(MemorySegment request, AssetResponse response) throws Throwable {
    try (var a = Arena.ofConfined()) {
      final var body = response.body();
      final var data = a.allocate(Math.max(1, body.length));
      MemorySegment.copy(body, 0, data, JAVA_BYTE, 0, body.length);
      final var bytes = (MemorySegment) G_BYTES_NEW.invokeExact(data, (long) body.length);
      final var stream = (MemorySegment) G_MEMORY_INPUT_STREAM_NEW_FROM_BYTES.invokeExact(bytes);
      G_BYTES_UNREF.invokeExact(bytes);

      final var resp = (MemorySegment) RESPONSE_NEW.invokeExact(stream, (long) body.length);
      // A NULL reason phrase makes WebKit use the standard one for the status.
      RESPONSE_SET_STATUS.invokeExact(resp, response.status(), MemorySegment.NULL);
      RESPONSE_SET_CONTENT_TYPE.invokeExact(resp, a.allocateFrom(response.contentType()));
      if (!response.headers().isEmpty()) {
        final var headers =
            (MemorySegment) SOUP_MESSAGE_HEADERS_NEW.invokeExact(SOUP_MESSAGE_HEADERS_RESPONSE);
        for (final var header : response.headers().entrySet()) {
          SOUP_MESSAGE_HEADERS_APPEND.invokeExact(
              headers, a.allocateFrom(header.getKey()), a.allocateFrom(header.getValue()));
        }
        RESPONSE_SET_HTTP_HEADERS.invokeExact(resp, headers);
      }
      REQUEST_FINISH_WITH_RESPONSE.invokeExact(request, resp);
      GLib.gObjectUnref(resp);
      GLib.gObjectUnref(stream);
    }
  }

  private static String string(MemorySegment ptr) {
    return ptr.address() == 0L ? "" : ptr.reinterpret(Long.MAX_VALUE).getString(0);
  }
}

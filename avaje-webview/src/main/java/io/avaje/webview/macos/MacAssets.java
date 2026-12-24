package io.avaje.webview.macos;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static io.avaje.webview.macos.ObjC.ALLOC_CLASS_PAIR;
import static io.avaje.webview.macos.ObjC.CLASS_ADD_METHOD;
import static io.avaje.webview.macos.ObjC.CLASS_CREATE_INSTANCE;
import static io.avaje.webview.macos.ObjC.MSG_SEND_ADDR;
import static io.avaje.webview.macos.ObjC.REGISTER_CLASS_PAIR;
import static io.avaje.webview.macos.ObjC.fromNSString;
import static io.avaje.webview.macos.ObjC.nsString;
import static io.avaje.webview.macos.ObjC.respondsTo;
import static io.avaje.webview.macos.ObjC.sel;
import static io.avaje.webview.macos.ObjC.send0;
import static io.avaje.webview.macos.ObjC.send1;
import static io.avaje.webview.macos.ObjC.send2;
import static io.avaje.webview.macos.ObjC.sendVoid0;
import static io.avaje.webview.macos.ObjC.sendVoid1;

import module java.base;

import io.avaje.webview.assets.AssetResponse;

/** A {@code WKURLSchemeHandler} for asset schemes, and the per-app {@code WKWebsiteDataStore}. */
final class MacAssets {

  /** Answers one asset request. */
  @FunctionalInterface
  interface Server {
    AssetResponse serve(String scheme, String method, String url);
  }

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  private static final Linker LINKER = Linker.nativeLinker();

  /**
   * {@code -[NSHTTPURLResponse initWithURL:(NSURL*) statusCode:(NSInteger) HTTPVersion:(NSString*)
   * headerFields:(NSDictionary*)]}
   */
  private static final MethodHandle MSG_SEND_HTTP_RESPONSE_INIT =
      LINKER.downcallHandle(
          MSG_SEND_ADDR,
          FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS));

  /** {@code +[NSData dataWithBytes:(const void*) length:(NSUInteger)]} */
  private static final MethodHandle MSG_SEND_DATA_WITH_BYTES =
      LINKER.downcallHandle(
          MSG_SEND_ADDR, FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG));

  /** {@code void(*)(id self, SEL _cmd, WKWebView* webView, id<WKURLSchemeTask> task)} */
  private static final FunctionDescriptor TASK_METHOD_DESC =
      FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS);

  private final Server server;

  private MacAssets(Server server) {
    this.server = server;
  }

  /**
   * Puts one scheme handler on {@code config} for every scheme.
   *
   * @param a a temporary arena for strings and selectors
   * @param callbackArena the window's arena, which keeps the method stubs alive
   * @param config the {@code WKWebViewConfiguration*} the web view will be made from
   * @param schemes the schemes to handle
   * @param server answers the requests
   */
  static void install(
      Arena a, Arena callbackArena, MemorySegment config, Set<String> schemes, Server server) {
    final var handler = new MacAssets(server).createHandler(a, callbackArena);
    for (final var scheme : schemes) {
      send2(config, sel(a, "setURLSchemeHandler:forURLScheme:"), handler, nsString(a, scheme));
    }
  }

  /** Gives {@code config} its own website data store for {@code dataDirectory}. */
  static void useDataStore(Arena a, MemorySegment config, Path dataDirectory) {
    final var storeClass = ObjC.getClass(a, "WKWebsiteDataStore");
    final var forIdentifier = sel(a, "dataStoreForIdentifier:");
    if (!respondsTo(a, storeClass, forIdentifier)) {
      log.log(
          WARNING,
          "dataDirectory needs macOS 14 or later. Using the shared website data store instead");
      return;
    }
    final var uuid =
        UUID.nameUUIDFromBytes(dataDirectory.toString().getBytes(StandardCharsets.UTF_8));
    final var nsUuid =
        send1(
            send0(ObjC.getClass(a, "NSUUID"), sel(a, "alloc")),
            sel(a, "initWithUUIDString:"),
            nsString(a, uuid.toString()));
    final var store = send1(storeClass, forIdentifier, nsUuid);
    sendVoid1(config, sel(a, "setWebsiteDataStore:"), store);
    sendVoid0(nsUuid, sel(a, "release"));
  }

  private MemorySegment createHandler(Arena a, Arena callbackArena) {
    try {
      final var cls =
          (MemorySegment)
              ALLOC_CLASS_PAIR.invokeExact(
                  ObjC.getClass(a, "NSObject"),
                  a.allocateFrom("JavaWebviewSchemeHandler_" + System.identityHashCode(this)),
                  0L);
      addTaskMethod(a, callbackArena, cls, "webView:startURLSchemeTask:", "onStart");
      addTaskMethod(a, callbackArena, cls, "webView:stopURLSchemeTask:", "onStop");
      REGISTER_CLASS_PAIR.invokeExact(cls);
      return (MemorySegment) CLASS_CREATE_INSTANCE.invokeExact(cls, 0L);
    } catch (final Throwable t) {
      throw new RuntimeException("Could not create the asset scheme handler", t);
    }
  }

  private void addTaskMethod(
      Arena a, Arena callbackArena, MemorySegment cls, String selector, String javaMethod)
      throws Throwable {
    final var mh =
        MethodHandles.lookup()
            .findVirtual(
                MacAssets.class,
                javaMethod,
                MethodType.methodType(
                    void.class,
                    MemorySegment.class,
                    MemorySegment.class,
                    MemorySegment.class,
                    MemorySegment.class))
            .bindTo(this);
    final var stub = LINKER.upcallStub(mh, TASK_METHOD_DESC, callbackArena);
    final var _ =
        (byte) CLASS_ADD_METHOD.invokeExact(cls, sel(a, selector), stub, a.allocateFrom("v@:@@"));
  }

  /**
   * {@code -webView:startURLSchemeTask:}. Answers the task straight away, so it is finished before
   * WebKit could stop it.
   */
  @SuppressWarnings("unused")
  private void onStart(
      MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment task) {
    try (var a = Arena.ofConfined()) {
      final var request = send0(task, sel(a, "request"));
      final var url = send0(request, sel(a, "URL"));
      final var scheme = fromNSString(a, send0(url, sel(a, "scheme")));
      final var method = fromNSString(a, send0(request, sel(a, "HTTPMethod")));
      final var response =
          server.serve(
              scheme,
              method.isEmpty() ? "GET" : method,
              fromNSString(a, send0(url, sel(a, "absoluteString"))));
      respond(a, task, url, response);
    } catch (final Throwable t) {
      log.log(ERROR, "Asset request failed", t);
    }
  }

  /** {@code -webView:stopURLSchemeTask:}. Nothing to stop, as {@link #onStart} never defers. */
  @SuppressWarnings("unused")
  private void onStop(
      MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment task) {}

  private static void respond(
      Arena a, MemorySegment task, MemorySegment url, AssetResponse response) throws Throwable {
    final var body = response.body();
    final var headers = send0(ObjC.getClass(a, "NSMutableDictionary"), sel(a, "dictionary"));
    final var setObject = sel(a, "setObject:forKey:");
    send2(headers, setObject, nsString(a, response.contentType()), nsString(a, "Content-Type"));
    send2(
        headers,
        setObject,
        nsString(a, Integer.toString(body.length)),
        nsString(a, "Content-Length"));
    for (final var header : response.headers().entrySet()) {
      send2(headers, setObject, nsString(a, header.getValue()), nsString(a, header.getKey()));
    }

    final var httpResponse =
        (MemorySegment)
            MSG_SEND_HTTP_RESPONSE_INIT.invokeExact(
                send0(ObjC.getClass(a, "NSHTTPURLResponse"), sel(a, "alloc")),
                sel(a, "initWithURL:statusCode:HTTPVersion:headerFields:"),
                url,
                (long) response.status(),
                nsString(a, "HTTP/1.1"),
                headers);
    sendVoid1(task, sel(a, "didReceiveResponse:"), httpResponse);
    sendVoid0(httpResponse, sel(a, "release"));

    if (body.length > 0) {
      final var bytes = a.allocate(body.length);
      MemorySegment.copy(body, 0, bytes, JAVA_BYTE, 0, body.length);
      final var data =
          (MemorySegment)
              MSG_SEND_DATA_WITH_BYTES.invokeExact(
                  ObjC.getClass(a, "NSData"),
                  sel(a, "dataWithBytes:length:"),
                  bytes,
                  (long) body.length);
      sendVoid1(task, sel(a, "didReceiveData:"), data);
    }
    sendVoid0(task, sel(a, "didFinish"));
  }
}

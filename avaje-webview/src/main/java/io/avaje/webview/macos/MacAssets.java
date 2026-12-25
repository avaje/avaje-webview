package io.avaje.webview.macos;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.System.Logger.Level.WARNING;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static io.avaje.webview.macos.ObjC.ALLOC_CLASS_PAIR;
import static io.avaje.webview.macos.ObjC.CLASS_ADD_METHOD;
import static io.avaje.webview.macos.ObjC.CLASS_CREATE_INSTANCE;
import static io.avaje.webview.macos.ObjC.MSG_SEND_ADDR;
import static io.avaje.webview.macos.ObjC.REGISTER_CLASS_PAIR;
import static io.avaje.webview.macos.ObjC.respondsTo;
import static io.avaje.webview.macos.ObjC.sel;
import static io.avaje.webview.macos.ObjC.send0;
import static io.avaje.webview.macos.ObjC.send1;
import static io.avaje.webview.macos.ObjC.send2;
import static io.avaje.webview.macos.ObjC.sendVoid0;
import static io.avaje.webview.macos.ObjC.sendVoid1;

import module java.base;

import io.avaje.webview.assets.AssetResponse;

/**
 * The {@code WKURLSchemeHandler} for asset schemes, and the per-app {@code WKWebsiteDataStore}.
 *
 * <p>One handler object serves every window: it finds the window's server by the {@code WKWebView}
 * each request comes from.
 */
final class MacAssets {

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
          MSG_SEND_ADDR,
          FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG),
          Linker.Option.critical(true));

  /** {@code void(*)(id self, SEL _cmd, WKWebView* webView, id<WKURLSchemeTask> task)} */
  private static final FunctionDescriptor TASK_METHOD_DESC =
      FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS);

  /** The server for each live {@code WKWebView*}, by address. */
  private static final Map<Long, BiFunction<String, String, AssetResponse>> servers =
      new ConcurrentHashMap<>();

  // Classes and selectors stay valid for the life of the process, so they are looked up once.
  private static final MemorySegment NS_STRING;
  private static final MemorySegment NS_DATA;
  private static final MemorySegment NS_MUTABLE_DICTIONARY;
  private static final MemorySegment NS_HTTP_URL_RESPONSE;
  private static final MemorySegment SEL_REQUEST;
  private static final MemorySegment SEL_URL;
  private static final MemorySegment SEL_HTTP_METHOD;
  private static final MemorySegment SEL_ABSOLUTE_STRING;
  private static final MemorySegment SEL_UTF8_STRING;
  private static final MemorySegment SEL_STRING_WITH_UTF8_STRING;
  private static final MemorySegment SEL_DICTIONARY;
  private static final MemorySegment SEL_SET_OBJECT_FOR_KEY;
  private static final MemorySegment SEL_ALLOC;
  private static final MemorySegment SEL_INIT_HTTP_RESPONSE;
  private static final MemorySegment SEL_RELEASE;
  private static final MemorySegment SEL_DATA_WITH_BYTES;
  private static final MemorySegment SEL_DID_RECEIVE_RESPONSE;
  private static final MemorySegment SEL_DID_RECEIVE_DATA;
  private static final MemorySegment SEL_DID_FINISH;

  // Retained NSStrings used by every response.
  private static final MemorySegment CONTENT_TYPE;
  private static final MemorySegment CONTENT_LENGTH;
  private static final MemorySegment HTTP_1_1;

  static {
    try (var a = Arena.ofConfined()) {
      NS_STRING = ObjC.getClass(a, "NSString");
      NS_DATA = ObjC.getClass(a, "NSData");
      NS_MUTABLE_DICTIONARY = ObjC.getClass(a, "NSMutableDictionary");
      NS_HTTP_URL_RESPONSE = ObjC.getClass(a, "NSHTTPURLResponse");
      SEL_REQUEST = sel(a, "request");
      SEL_URL = sel(a, "URL");
      SEL_HTTP_METHOD = sel(a, "HTTPMethod");
      SEL_ABSOLUTE_STRING = sel(a, "absoluteString");
      SEL_UTF8_STRING = sel(a, "UTF8String");
      SEL_STRING_WITH_UTF8_STRING = sel(a, "stringWithUTF8String:");
      SEL_DICTIONARY = sel(a, "dictionary");
      SEL_SET_OBJECT_FOR_KEY = sel(a, "setObject:forKey:");
      SEL_ALLOC = sel(a, "alloc");
      SEL_INIT_HTTP_RESPONSE = sel(a, "initWithURL:statusCode:HTTPVersion:headerFields:");
      SEL_RELEASE = sel(a, "release");
      SEL_DATA_WITH_BYTES = sel(a, "dataWithBytes:length:");
      SEL_DID_RECEIVE_RESPONSE = sel(a, "didReceiveResponse:");
      SEL_DID_RECEIVE_DATA = sel(a, "didReceiveData:");
      SEL_DID_FINISH = sel(a, "didFinish");
      final var retain = sel(a, "retain");
      CONTENT_TYPE = send0(nsString(a, "Content-Type"), retain);
      CONTENT_LENGTH = send0(nsString(a, "Content-Length"), retain);
      HTTP_1_1 = send0(nsString(a, "HTTP/1.1"), retain);
    }
  }

  private MacAssets() {}

  /**
   * Puts the scheme handler on {@code config} for every scheme. Requests reach a server once its
   * web view is {@linkplain #attach attached}.
   *
   * @param a a temporary arena for strings and selectors
   * @param config the {@code WKWebViewConfiguration*} the web view will be made from
   * @param schemes the schemes to handle
   */
  static void install(Arena a, MemorySegment config, Set<String> schemes) {
    final var handler = Handler.INSTANCE;
    final var setHandler = sel(a, "setURLSchemeHandler:forURLScheme:");
    for (final var scheme : schemes) {
      send2(config, setHandler, handler, nsString(a, scheme));
    }
  }

  /**
   * Sends requests from {@code webView} to {@code server}, which answers from the HTTP method and
   * URL, until {@link #detach}.
   */
  static void attach(MemorySegment webView, BiFunction<String, String, AssetResponse> server) {
    servers.put(webView.address(), server);
  }

  static void detach(MemorySegment webView) {
    servers.remove(webView.address());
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

  /**
   * {@code -webView:startURLSchemeTask:}. Answers the task straight away, so it is finished before
   * WebKit could stop it.
   */
  @SuppressWarnings("unused")
  private static void onStart(
      MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment task) {
    try (var a = Arena.ofConfined()) {
      final var request = send0(task, SEL_REQUEST);
      final var url = send0(request, SEL_URL);
      final var server = servers.get(webView.address());
      final var response =
          server == null
              ? AssetResponse.notFound()
              : server.apply(
                  javaString(send0(request, SEL_HTTP_METHOD)),
                  javaString(send0(url, SEL_ABSOLUTE_STRING)));
      respond(a, task, url, response);
    } catch (final Throwable t) {
      log.log(ERROR, "Asset request failed", t);
    }
  }

  /** {@code -webView:stopURLSchemeTask:}. Nothing to stop, as {@link #onStart} never defers. */
  @SuppressWarnings("unused")
  private static void onStop(
      MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment task) {}

  private static void respond(
      Arena a, MemorySegment task, MemorySegment url, AssetResponse response) throws Throwable {
    final var body = response.body();
    final var headers = send0(NS_MUTABLE_DICTIONARY, SEL_DICTIONARY);
    send2(headers, SEL_SET_OBJECT_FOR_KEY, nsString(a, response.contentType()), CONTENT_TYPE);
    send2(
        headers,
        SEL_SET_OBJECT_FOR_KEY,
        nsString(a, Integer.toString(body.length)),
        CONTENT_LENGTH);
    for (final var header : response.headers().entrySet()) {
      send2(
          headers,
          SEL_SET_OBJECT_FOR_KEY,
          nsString(a, header.getValue()),
          nsString(a, header.getKey()));
    }

    final var httpResponse =
        (MemorySegment)
            MSG_SEND_HTTP_RESPONSE_INIT.invokeExact(
                send0(NS_HTTP_URL_RESPONSE, SEL_ALLOC),
                SEL_INIT_HTTP_RESPONSE,
                url,
                (long) response.status(),
                HTTP_1_1,
                headers);
    sendVoid1(task, SEL_DID_RECEIVE_RESPONSE, httpResponse);
    sendVoid0(httpResponse, SEL_RELEASE);

    if (body.length > 0) {
      final var data =
          (MemorySegment)
              MSG_SEND_DATA_WITH_BYTES.invokeExact(
                  NS_DATA, SEL_DATA_WITH_BYTES, MemorySegment.ofArray(body), (long) body.length);
      sendVoid1(task, SEL_DID_RECEIVE_DATA, data);
    }
    sendVoid0(task, SEL_DID_FINISH);
  }

  /** An autoreleased {@code NSString} copy of {@code s}. */
  private static MemorySegment nsString(Arena a, String s) {
    return send1(NS_STRING, SEL_STRING_WITH_UTF8_STRING, a.allocateFrom(s));
  }

  /** The Java copy of an {@code NSString}, or {@code ""} for {@code nil}. */
  private static String javaString(MemorySegment ns) {
    if (ns.address() == 0) {
      return "";
    }
    return send0(ns, SEL_UTF8_STRING).reinterpret(Long.MAX_VALUE).getString(0);
  }

  /** The one scheme handler object, made on first use. */
  private static final class Handler {

    static final MemorySegment INSTANCE = create();

    private static MemorySegment create() {
      try (var a = Arena.ofConfined()) {
        final var name = a.allocateFrom("AvajeWebviewSchemeHandler");
        var cls =
            (MemorySegment) ALLOC_CLASS_PAIR.invokeExact(ObjC.getClass(a, "NSObject"), name, 0L);
        if (cls.address() == 0) {
          // Already registered, by another copy of this library in the process.
          cls = ObjC.getClass(a, "AvajeWebviewSchemeHandler");
        } else {
          addTaskMethod(a, cls, "webView:startURLSchemeTask:", "onStart");
          addTaskMethod(a, cls, "webView:stopURLSchemeTask:", "onStop");
          REGISTER_CLASS_PAIR.invokeExact(cls);
        }
        // Kept for the life of the process, like the stubs behind its methods.
        return (MemorySegment) CLASS_CREATE_INSTANCE.invokeExact(cls, 0L);
      } catch (final Throwable t) {
        throw new ExceptionInInitializerError(t);
      }
    }

    private static void addTaskMethod(
        Arena a, MemorySegment cls, String selector, String javaMethod) throws Throwable {
      final var mh =
          MethodHandles.lookup()
              .findStatic(
                  MacAssets.class,
                  javaMethod,
                  MethodType.methodType(
                      void.class,
                      MemorySegment.class,
                      MemorySegment.class,
                      MemorySegment.class,
                      MemorySegment.class));
      final var stub = LINKER.upcallStub(mh, TASK_METHOD_DESC, Arena.global());
      final var _ =
          (byte)
              CLASS_ADD_METHOD.invokeExact(cls, sel(a, selector), stub, a.allocateFrom("v@:@@"));
    }
  }
}

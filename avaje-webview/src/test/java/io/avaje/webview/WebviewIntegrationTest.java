package io.avaje.webview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.avaje.webview.assets.AssetHandler;
import io.avaje.webview.assets.AssetResponse;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class WebviewIntegrationTest {

  private static void rethrow(AtomicReference<Throwable> failure) {
    final var t = failure.get();
    if (t instanceof final AssertionError ae) {
      throw ae;
    }
    if (t != null) {
      throw new RuntimeException(t);
    }
  }

  // -------------------------------------------------------------------------
  // Lifecycle
  // -------------------------------------------------------------------------

  @Test
  void startAndTerminate() {
    try (var w = Webview.builder().build()) {
      w.dispatch(w::close);
      w.run();
    }
  }

  @Test
  void closeIsIdempotent() {
    try (var w = Webview.builder().build()) {
      w.dispatch(
          () -> {
            w.close();
            w.close();
          });
      w.run();
    }
  }

  @Test
  void closeFromBackgroundThread() {
    try (var w = Webview.builder().build()) {
      // Signal from inside the event loop so the webview is fully running before we close.
      w.bind(
          "__ready__",
          _ -> {
            Thread.ofVirtual().start(w::close);
            return "null";
          });
      w.setHTML("<h1>Hello World!</h1><script>window.__ready__();</script>");
      w.run();
    }
  }

  @Test
  void nativeWindowPointerNonNull() {
    try (var w = Webview.builder().build()) {
      assertNotEquals(0L, w.nativeWindowPointer().address());
      w.dispatch(w::close);
      w.run();
    }
  }

  // -------------------------------------------------------------------------
  // Bindings: invocation
  // -------------------------------------------------------------------------

  @Test
  void bindCallbackRuns() {
    final var called = new AtomicBoolean(false);

    try (var w = Webview.builder().build()) {
      w.bind(
          "ping",
          _ -> {
            called.set(true);
            w.dispatch(w::close);
            return "null";
          });
      w.setHTML("<script>window.ping();</script>");
      w.run();
    }
    assertTrue(called.get(), "bind callback was never invoked");
  }

  @Test
  void multipleBindingsAllInvoked() {
    final var callCount = new AtomicInteger(0);
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind(
          "a",
          _ -> {
            callCount.incrementAndGet();
            return "null";
          });
      w.bind(
          "b",
          _ -> {
            callCount.incrementAndGet();
            return "null";
          });
      w.bind(
          "c",
          _ -> {
            callCount.incrementAndGet();
            return "null";
          });
      w.bind(
          "done",
          _ -> {
            try {
              assertEquals(3, callCount.get());
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML(
          "<script>Promise.all([window.a(), window.b(), window.c()]).then(() => window.done());</script>");
      w.run();
    }
    rethrow(failure);
    assertEquals(3, callCount.get());
  }

  @Test
  void bindWithJsonParams() {
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind(
          "test",
          req -> {
            try {
              assertEquals("[\"hello\",42,true]", req);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.test('hello', 42, true);</script>");
      w.run();
    }
    rethrow(failure);
  }

  @Test
  void bindReturnValueReachesJs() {
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind("getData", _ -> "\"hello world\"");
      w.bind(
          "check",
          req -> {
            try {
              assertEquals("[\"hello world\"]", req);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.getData().then(r => window.check(r));</script>");
      w.run();
    }
    rethrow(failure);
  }

  @Test
  void bindReturnNullJsonResolvesWithNull() {
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind("getNull", _ -> "null");
      w.bind(
          "check",
          req -> {
            try {
              assertEquals("[null]", req);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.getNull().then(r => window.check(r));</script>");
      w.run();
    }
    rethrow(failure);
  }

  @Test
  void bindAndUnbind() {
    final var failure = new AtomicReference<Throwable>();
    final var counter = new AtomicInteger(0);

    try (var w = Webview.builder().build()) {
      w.bind(
          "test",
          req -> {
            try {
              switch (req) {
                case "[0]" -> {
                  assertEquals(0, counter.get());
                  w.bind(
                      "increment",
                      _ -> {
                        counter.incrementAndGet();
                        return "null";
                      });
                  w.eval(
                      "try{window.increment().then(r=>window.test(1)).catch(()=>window.test(1,1))}catch{window.test(1,1)}");
                }
                case "[1]" -> {
                  assertEquals(1, counter.get());
                  w.unbind("increment");
                  w.eval(
                      "try{window.increment().then(r=>window.test(2)).catch(()=>window.test(2,1))}catch{window.test(2,1)}");
                }
                case "[2,1]" -> {
                  assertEquals(1, counter.get());
                  w.bind(
                      "increment",
                      _ -> {
                        counter.incrementAndGet();
                        return "null";
                      });
                  w.eval(
                      "try{window.increment().then(r=>window.test(3)).catch(()=>window.test(3,1))}catch{window.test(3,1)}");
                }
                case "[3]" -> {
                  assertEquals(2, counter.get());
                  w.dispatch(w::close);
                }
                default -> {
                  failure.set(new AssertionError("Unexpected args: " + req));
                  w.dispatch(w::close);
                }
              }
            } catch (final Throwable t) {
              failure.set(t);
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.test(0);</script>");
      w.run();
    }
    rethrow(failure);
  }

  // -------------------------------------------------------------------------
  // Bindings: return value contract
  // -------------------------------------------------------------------------

  @Test
  void bindingReturnMustBeJson() {
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().enableDeveloperTools(true).build()) {
      w.bind("loadData", _ -> "\"hello\"");
      w.bind(
          "endTest",
          req -> {
            try {
              assertNotEquals("[1]", req, "Promise rejected — binding must return valid JSON");
              assertNotEquals("[2]", req, "Unexpected synchronous throw");
              assertEquals("[0]", req);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML(
          """
          <script>
            try {
              window.loadData()
                .then(() => window.endTest(0))
                .catch(() => window.endTest(1));
            } catch {
              window.endTest(2);
            }
          </script>""");
      w.run();
    }
    rethrow(failure);
  }

  @Test
  void bindingReturnMustNotBeJs() {
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind("loadData", _ -> "(()=>{document.body.innerHTML='gotcha';return 'hello';})()");
      w.bind(
          "endTest",
          req -> {
            try {
              assertNotEquals("[0]", req, "Promise resolved — raw JS must be rejected");
              assertNotEquals("[2]", req, "Unexpected synchronous throw");
              assertEquals("[1]", req);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML(
          """
          <script>
            try {
              window.loadData()
                .then(() => window.endTest(0))
                .catch(() => window.endTest(1));
            } catch {
              window.endTest(2);
            }
          </script>""");
      w.run();
    }
    rethrow(failure);
  }

  // -------------------------------------------------------------------------
  // eval
  // -------------------------------------------------------------------------

  @Test
  void evalInvokesBinding() {
    final var called = new AtomicBoolean(false);

    try (var w = Webview.builder().build()) {
      w.bind(
          "done",
          _ -> {
            called.set(true);
            w.dispatch(w::close);
            return "null";
          });
      w.bind(
          "ready",
          _ -> {
            w.eval("window.done()");
            return "null";
          });
      w.setHTML("<script>window.ready();</script>");
      w.run();
    }
    assertTrue(called.get(), "eval did not invoke binding");
  }

  // -------------------------------------------------------------------------
  // init script
  // -------------------------------------------------------------------------

  @Test
  void setInitScriptRunsOnLoad() {
    final var failure = new AtomicReference<Throwable>();
    final var called = new AtomicBoolean(false);

    try (var w = Webview.builder().build()) {
      w.setInitScript("window.__initRan = true;");
      w.bind(
          "check",
          req -> {
            try {
              assertEquals("[true]", req);
              called.set(true);
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.check(window.__initRan === true);</script>");
      w.run();
    }
    rethrow(failure);
    assertTrue(called.get());
  }

  @Test
  void bindAvailableInInitScriptWhenSetBeforeBind() {
    final var called = new AtomicBoolean(false);
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.setInitScript("window.__initReady__ && window.__initReady__('ok');");
      w.bind(
          "__initReady__",
          req -> {
            try {
              assertEquals("[\"ok\"]", req);
              called.set(true);
            } catch (final Throwable t) {
              failure.set(t);
            }
            w.dispatch(w::close);
            return "null";
          });
      w.setHTML("<html></html>");
      w.run();
    }
    rethrow(failure);
    assertTrue(called.get(), "bound function was not available when init script ran");
  }

  // -------------------------------------------------------------------------
  // setHTML: content replacement
  // -------------------------------------------------------------------------

  @Test
  void setHTMLCanBeCalledMultipleTimes() {
    final var callCount = new AtomicInteger(0);
    final var failure = new AtomicReference<Throwable>();

    try (var w = Webview.builder().build()) {
      w.bind(
          "loaded",
          req -> {
            final var count = callCount.incrementAndGet();
            if (count == 1) {
              assertEquals("[1]", req);
              w.setHTML("<script>window.loaded(2);</script>");
            } else {
              try {
                assertEquals("[2]", req);
              } catch (final Throwable t) {
                failure.set(t);
              } finally {
                w.dispatch(w::close);
              }
            }
            return "null";
          });
      w.setHTML("<script>window.loaded(1);</script>");
      w.run();
    }
    rethrow(failure);
    assertEquals(2, callCount.get());
  }

  // -------------------------------------------------------------------------
  // setHTML: file and large content
  // -------------------------------------------------------------------------

  @Test
  void setHTMLFromFile() throws IOException {
    final var called = new AtomicBoolean(false);

    try (var w = Webview.builder().build()) {
      w.bind(
          "fileLoaded",
          _ -> {
            called.set(true);
            w.dispatch(w::close);
            return "null";
          });
      final String html;
      try (var is = getClass().getResourceAsStream("/test-page.html")) {
        html = new String(is.readAllBytes(), StandardCharsets.UTF_8);
      }
      w.setHTML(html);
      w.run();
    }
    assertTrue(called.get(), "fileLoaded binding was never invoked");
  }

  @Test
  void setHTMLLargeContent() {
    final var called = new AtomicBoolean(false);

    final var sb = new StringBuilder();
    sb.append("<!DOCTYPE html><html><body>");
    for (int i = 0; i < 10_000; i++) {
      sb.append("<p>Paragraph ")
          .append(i)
          .append(
              " — padding content to make this payload large enough to exercise the IPC path.</p>");
    }
    sb.append("<script>window.largeContentLoaded();</script></body></html>");

    try (var w = Webview.builder().build()) {
      w.bind(
          "largeContentLoaded",
          _ -> {
            called.set(true);
            w.dispatch(w::close);
            return "null";
          });
      w.setHTML(sb.toString());
      w.run();
    }
    assertTrue(called.get(), "largeContentLoaded binding was never invoked");
  }

  @Test
  void setHTMLLargeFileContent() throws IOException {
    final var called = new AtomicBoolean(false);

    final var sb = new StringBuilder();
    sb.append("<!DOCTYPE html><html><body>");
    for (int i = 0; i < 10_000; i++) {
      sb.append("<p>Paragraph ")
          .append(i)
          .append(
              " — padding content to make this file large enough to exercise the IPC path.</p>");
    }
    sb.append("<script>window.largeFileLoaded();</script></body></html>");

    final var tmp = Files.createTempFile("webview-large-", ".html");
    try {
      Files.writeString(tmp, sb.toString());

      try (var w = Webview.builder().build()) {
        w.bind(
            "largeFileLoaded",
            _ -> {
              called.set(true);
              w.dispatch(w::close);
              return "null";
            });
        w.setHTML(Files.readString(tmp));
        w.run();
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
    assertTrue(called.get(), "largeFileLoaded binding was never invoked");
  }

  // -------------------------------------------------------------------------
  // navigate: file URL
  // -------------------------------------------------------------------------

  @Test
  void navigateToFileUrl() throws IOException {
    final var called = new AtomicBoolean(false);

    final var tmp = Files.createTempFile("webview-nav-", ".html");
    try {
      Files.writeString(tmp, "<html><body><script>window.fileNavLoaded();</script></body></html>");

      try (var w = Webview.builder().build()) {
        w.bind(
            "fileNavLoaded",
            _ -> {
              called.set(true);
              w.dispatch(w::close);
              return "null";
            });
        w.navigate(tmp.toUri().toString());
        w.run();
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
    assertTrue(called.get(), "fileNavLoaded binding was never invoked");
  }

  @Test
  void navigateToLargeFileUrl() throws IOException {
    final var called = new AtomicBoolean(false);

    final var sb = new StringBuilder();
    sb.append("<!DOCTYPE html><html><body>");
    for (int i = 0; i < 10_000; i++) {
      sb.append("<p>Paragraph ")
          .append(i)
          .append(
              " — padding content to make this file large enough to exercise the IPC path.</p>");
    }
    sb.append("<script>window.largeFileNavLoaded();</script></body></html>");

    final var tmp = Files.createTempFile("webview-large-nav-", ".html");
    try {
      Files.writeString(tmp, sb.toString());

      try (var w = Webview.builder().build()) {
        w.bind(
            "largeFileNavLoaded",
            _ -> {
              called.set(true);
              w.dispatch(w::close);
              return "null";
            });
        w.navigate(tmp.toUri().toString());
        w.run();
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
    assertTrue(called.get(), "largeFileNavLoaded binding was never invoked");
  }

  // -------------------------------------------------------------------------
  // evalResult
  // -------------------------------------------------------------------------

  /** Loads a page, evaluates {@code expression} once it is ready, and returns value or error. */
  private static Object evalResultOnLoad(String expression) {
    final var outcome = new AtomicReference<Object>();
    try (var w = Webview.builder().build()) {
      w.bind(
          "__ready__",
          _ -> {
            w.evalResult(expression)
                .whenComplete(
                    (value, error) -> {
                      outcome.set(error != null ? error : value);
                      w.dispatch(w::close);
                    });
            return "null";
          });
      w.setHTML("<script>window.answer = 42; window.__ready__();</script>");
      w.run();
    }
    return outcome.get();
  }

  @Test
  void evalResultReturnsJson() {
    assertEquals("{\"a\":[1,\"two\"],\"b\":42}", evalResultOnLoad("({ a: [1, 'two'], b: answer })"));
  }

  @Test
  void evalResultReturnsString() {
    assertEquals("\"h\u00e9llo \\\"q\\\"\"", evalResultOnLoad("'h\u00e9llo \"q\"'"));
  }

  @Test
  void evalResultUndefinedIsNull() {
    assertEquals("null", evalResultOnLoad("undefined"));
  }

  @Test
  void evalResultAwaitsPromise() {
    assertEquals("7", evalResultOnLoad("await new Promise(r => setTimeout(() => r(7), 10))"));
  }

  @Test
  void evalResultThrowFails() {
    final var error = evalResultOnLoad("(() => { throw new TypeError('boom'); })()");
    final var cause = assertInstanceOf(JavaScriptException.class, error);
    assertEquals("TypeError: boom", cause.getMessage());
  }

  @Test
  void evalResultRejectFails() {
    final var error = evalResultOnLoad("Promise.reject('nope')");
    assertEquals("nope", assertInstanceOf(JavaScriptException.class, error).getMessage());
  }

  @Test
  void evalResultSyntaxErrorFails() {
    final var error = evalResultOnLoad("1 +* 2");
    assertInstanceOf(JavaScriptException.class, error);
  }

  @Test
  void evalResultUnserializableFails() {
    final var error = evalResultOnLoad("(() => { const o = {}; o.self = o; return o; })()");
    assertInstanceOf(JavaScriptException.class, error);
  }

  @Test
  void evalResultConcurrentCallsKeepTheirResults() {
    final var failure = new AtomicReference<Throwable>();
    try (var w = Webview.builder().build()) {
      w.bind(
          "__ready__",
          _ -> {
            final var one = w.evalResult("await new Promise(r => setTimeout(() => r(1), 30))");
            final var two = w.evalResult("2");
            one.thenCombine(two, (a, b) -> a + "," + b)
                .whenComplete(
                    (value, error) -> {
                      try {
                        assertEquals("1,2", value);
                      } catch (final Throwable t) {
                        failure.set(t);
                      } finally {
                        w.dispatch(w::close);
                      }
                    });
            return "null";
          });
      w.setHTML("<script>window.__ready__();</script>");
      w.run();
    }
    rethrow(failure);
  }

  @Test
  void evalResultBlockingOnUiThreadThrows() {
    final var outcome = new AtomicReference<Object>();
    try (var w = Webview.builder().build()) {
      w.bind(
          "__ready__",
          _ -> {
            try {
              outcome.set(w.evalResult("1").thenApply(v -> v).join());
            } catch (final Throwable t) {
              outcome.set(t);
            } finally {
              w.dispatch(w::close);
            }
            return "null";
          });
      w.setHTML("<script>window.__ready__();</script>");
      w.run();
    }
    assertInstanceOf(IllegalStateException.class, outcome.get());
  }

  @Test
  void evalResultBlockingOffUiThreadWorks() throws Exception {
    final var outcome = new AtomicReference<Object>();
    try (var w = Webview.builder().build()) {
      w.bind(
          "__ready__",
          _ -> {
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        outcome.set(w.evalResult("answer").get(5, TimeUnit.SECONDS));
                      } catch (final Throwable t) {
                        outcome.set(t);
                      } finally {
                        w.close();
                      }
                    });
            return "null";
          });
      w.setHTML("<script>window.answer = 42; window.__ready__();</script>");
      w.run();
    }
    assertEquals("42", outcome.get());
  }

  // -------------------------------------------------------------------------
  // getUrl and user agent
  // -------------------------------------------------------------------------

  @Test
  void getUrlReturnsLoadedPage() {
    final var url = new AtomicReference<String>();
    try (var w = Webview.builder().navigate("data:text/html,<p>hi</p>").build()) {
      w.onPageLoaded(
          _ -> {
            url.set(w.getPageUrl());
            w.close();
          });
      w.run();
    }
    assertTrue(url.get().startsWith("data:text/html"), url.get());
  }

  @Test
  void getUrlFromBackgroundThread() {
    final var url = new AtomicReference<String>();
    try (var w = Webview.builder().navigate("about:blank").build()) {
      w.onPageLoaded(
          _ ->
              Thread.ofVirtual()
                  .start(
                      () -> {
                        url.set(w.getPageUrl());
                        w.close();
                      }));
      w.run();
    }
    assertEquals("about:blank", url.get());
  }

  @Test
  void getUrlAfterSetHtml() {
    final var url = new AtomicReference<String>();
    try (var w = Webview.builder().html("<p>hi</p>").build()) {
      w.onPageLoaded(
          _ -> {
            url.set(w.getPageUrl());
            w.close();
          });
      w.run();
    }
    assertEquals("about:blank", url.get());
  }

  @Test
  void builderUserAgentAppliesToFirstPage() {
    assertEquals("\"builder-agent/1.0\"", userAgentOf(Webview.builder().userAgent("builder-agent/1.0")));
  }

  private static String userAgentOf(Webview.Builder builder) {
    final var agent = new AtomicReference<Object>();
    try (var w = builder.html("<p>hi</p>").build()) {
      w.onPageLoaded(
          _ ->
              w.evalResult("navigator.userAgent")
                  .whenComplete(
                      (value, error) -> {
                        agent.set(error != null ? error : value);
                        w.close();
                      }));
      w.run();
    }
    return String.valueOf(agent.get());
  }

  @Test
  void setUserAgentAppliesToNextPage() {
    final var agent = new AtomicReference<Object>();
    final var loads = new AtomicInteger();
    try (var w = Webview.builder().build()) {
      w.onPageLoaded(
          _ -> {
            if (loads.incrementAndGet() == 1) {
              w.setUserAgent("runtime-agent/2.0");
              w.setHTML("<p>second</p>");
              return;
            }
            w.evalResult("navigator.userAgent")
                .whenComplete(
                    (value, error) -> {
                      agent.set(error != null ? error : value);
                      w.close();
                    });
          });
      w.run();
    }
    assertEquals("\"runtime-agent/2.0\"", String.valueOf(agent.get()));
  }

  // -------------------------------------------------------------------------
  // Window events and state
  // -------------------------------------------------------------------------

  @Test
  void pageLoadedReportsUrl() {
    final var urls = new CopyOnWriteArrayList<String>();
    try (var w = Webview.builder().navigate("data:text/html,<p>hi</p>").build()) {
      w.onPageLoaded(
          url -> {
            urls.add(url);
            w.close();
          });
      w.run();
    }
    assertEquals(1, urls.size());
    assertTrue(urls.getFirst().startsWith("data:text/html"), urls.getFirst());
  }

  @Test
  void resizeReportsContentSize() {
    final var sizes = new CopyOnWriteArrayList<WindowSize>();
    try (var w = Webview.builder().width(640).height(480).build()) {
      w.onResize(
          size -> {
            sizes.add(size);
            if (sizes.size() == 1) {
              w.setSize(500, 400);
            } else if (size.equals(new WindowSize(500, 400))) {
              w.close();
            }
          });
      w.run();
    }
    assertEquals(new WindowSize(640, 480), sizes.getFirst());
    assertEquals(new WindowSize(500, 400), sizes.getLast());
  }

  @Test
  void getSizeFromBackgroundThread() {
    final var size = new AtomicReference<WindowSize>();
    try (var w = Webview.builder().width(640).height(480).build()) {
      w.onResize(
          _ ->
              Thread.ofVirtual()
                  .start(
                      () -> {
                        size.set(w.getSize());
                        w.close();
                      }));
      w.run();
    }
    assertEquals(new WindowSize(640, 480), size.get());
  }

  @Test
  void hiddenWindowStillLoadsAndRunsBindings() {
    final var called = new AtomicBoolean(false);
    final var failure = new AtomicReference<Throwable>();
    try (var w = Webview.builder().showOnFirstLoad(false).build()) {
      w.bind(
          "ping",
          _ -> {
            try {
              called.set(true);
              assertEquals(false, w.isFullscreen());
              assertEquals(false, w.isMinimized());
            } catch (final Throwable t) {
              failure.set(t);
            } finally {
              w.close();
            }
            return "null";
          });
      w.setHTML("<script>window.ping();</script>");
      w.run();
    }
    rethrow(failure);
    assertTrue(called.get(), "hidden window never ran its page");
  }

  @Test
  void showAndHideAfterLoad() {
    final var loaded = new AtomicInteger();
    try (var w = Webview.builder().showOnFirstLoad(false).build()) {
      w.onPageLoaded(
          _ -> {
            loaded.incrementAndGet();
            w.showWindow().hideWindow().showWindow();
            w.close();
          });
      w.run();
    }
    assertEquals(1, loaded.get());
  }

  // -------------------------------------------------------------------------
  // Multiple windows
  // -------------------------------------------------------------------------

  /**
   * Creates a second window from a background platform thread while the first window's GTK event
   * loop is already running. The second window dispatches its init to the GTK thread and blocks its
   * own run() on a CountDownLatch. Both bindings must fire; w2 closes before w1 so that openWindows
   * reaches 0 only after w2's latch is signaled and w2.run() can return.
   */
  @Test
  void multipleWindowsBothBindingsFire() throws InterruptedException {
    final var w1Pinged = new AtomicBoolean(false);
    final var w2Pinged = new AtomicBoolean(false);
    final var failure = new AtomicReference<Throwable>();
    final var w2Thread = new AtomicReference<Thread>();

    try (var w1 = Webview.builder().build()) {
      w1.bind(
          "ping1",
          _ -> {
            w1Pinged.set(true);
            // Spawn a platform thread (not virtual) so GTK thread-identity checks work correctly.
            final var t =
                Thread.ofPlatform()
                    .start(
                        () -> {
                          try (var w2 = Webview.builder().build()) {
                            w2.bind(
                                "ping2",
                                _ -> {
                                  try {
                                    w2Pinged.set(true);
                                    // Close w2 first (openWindows 2→1), then w1 (1→0 stops the GTK
                                    // loop).
                                    // Both dispatch() calls run immediately since we are on the GTK
                                    // thread here.
                                    w2.dispatch(w2::close);
                                    w1.dispatch(w1::close);
                                  } catch (final Throwable t2) {
                                    failure.set(t2);
                                    w1.dispatch(w1::close);
                                  }
                                  return "null";
                                });
                            w2.setHTML("<script>window.ping2();</script>");
                            w2.run(); // blocks on windowClosedLatch until w2 is closed above
                          } catch (final Throwable t2) {
                            failure.set(t2);
                            w1.dispatch(w1::close);
                          }
                        });
            w2Thread.set(t);
            return "null";
          });

      w1.setHTML("<script>window.ping1();</script>");
      w1.run();

      // Join the w2 thread so assertions see its writes.
      final var t = w2Thread.get();
      if (t != null) {
        t.join(5_000);
      }
    }

    rethrow(failure);
    assertTrue(w1Pinged.get(), "window 1 ping was not called");
    assertTrue(w2Pinged.get(), "window 2 ping was not called");
  }

  // -------------------------------------------------------------------------
  // Navigation control
  // -------------------------------------------------------------------------

  /** Closes {@code w} from a background thread after {@code millis}, leaving time for events. */
  private static void closeLater(Webview w, long millis) {
    Thread.ofPlatform()
        .start(
            () -> {
              try {
                Thread.sleep(millis);
              } catch (final InterruptedException e) {
                return;
              }
              w.close();
            });
  }

  @Test
  void navigationCheckSkipsLoadsStartedFromJava() {
    final var checked = new CopyOnWriteArrayList<String>();
    final var loads = new AtomicInteger();
    try (var w = Webview.builder().html("<p>first</p>").build()) {
      w.onNavigate(
          url -> {
            checked.add(url);
            return false;
          });
      w.onPageLoaded(
          _ -> {
            if (loads.incrementAndGet() == 1) {
              w.navigate("data:text/html,<p>second</p>");
            } else {
              w.close();
            }
          });
      w.run();
    }
    assertEquals(2, loads.get());
    assertEquals(List.of(), checked);
  }

  @Test
  void navigationCheckCanBlockPageNavigation() {
    final var checked = new CopyOnWriteArrayList<String>();
    final var loads = new AtomicInteger();
    try (var w =
        Webview.builder()
            .html(
                """
                <script>
                  window.addEventListener('load', () => {
                    location.href = 'https://blocked.invalid/';
                  });
                </script>
                """)
            .build()) {
      w.onNavigate(
          url -> {
            checked.add(url);
            closeLater(w, 500);
            return false;
          });
      w.onPageLoaded(_ -> loads.incrementAndGet());
      w.run();
    }
    assertEquals(List.of("https://blocked.invalid/"), checked);
    assertEquals(1, loads.get());
  }

  @Test
  void navigationCheckCanAllowPageNavigation() {
    final var checked = new CopyOnWriteArrayList<String>();
    final var loaded = new CopyOnWriteArrayList<String>();
    try (var w =
        Webview.builder()
            .html(
                """
                <script>
                  window.addEventListener('load', () => {
                    location.href = 'about:blank';
                  });
                </script>
                """)
            .build()) {
      w.onNavigate(
          url -> {
            checked.add(url);
            return true;
          });
      w.onPageLoaded(
          url -> {
            loaded.add(url);
            if (loaded.size() == 2) {
              w.close();
            }
          });
      w.run();
    }
    assertEquals(List.of("about:blank"), checked);
    assertEquals("about:blank", loaded.getLast());
  }

  @Test
  void navigationCheckCoversIframes() {
    final var checked = new CopyOnWriteArrayList<String>();
    final var loads = new AtomicInteger();
    try (var w =
        Webview.builder().html("<iframe src='https://frame.invalid/'></iframe>").build()) {
      w.onNavigate(
          url -> {
            checked.add(url);
            return false;
          });
      w.onPageLoaded(
          _ -> {
            loads.incrementAndGet();
            closeLater(w, 1000);
          });
      w.run();
    }
    // Blocking the iframe leaves the page itself alone.
    assertEquals(List.of("https://frame.invalid/"), checked);
    assertEquals(1, loads.get());
  }

  // -------------------------------------------------------------------------
  // Assets
  // -------------------------------------------------------------------------

  @Test
  void assetsServeModulesFetchAndStorage() throws Exception {
    final var files =
        Map.of(
            "/index.html",
            "<script type='module' src='/main.js'></script>",
            "/main.js",
            """
            import { answer } from './answer.js';
            localStorage.setItem('k', 'v');
            const data = await (await fetch('/data.json')).json();
            const missing = (await fetch('/missing.txt')).status;
            window.__report__(location.origin, answer, data.n, localStorage.getItem('k'), missing,
                window.isSecureContext);
            """,
            "/answer.js",
            "export const answer = 42;",
            "/data.json",
            "{\"n\": 7}");
    final var report = new AtomicReference<String>();
    final var dataDir = Files.createTempDirectory("webview-data");
    try (var w =
        Webview.builder()
            .assets(
                "app",
                request -> {
                  final var body = files.get(request.path());
                  return body == null
                      ? null
                      : AssetResponse.ok(
                          body, AssetHandler.contentType(request.path()).split(";")[0]);
                })
            .dataDirectory(dataDir)
            .navigate(Webview.assetUrl("app", "/index.html"))
            .build()) {
      w.bind(
          "__report__",
          args -> {
            report.set(args);
            w.close();
            return "null";
          });
      w.run();
    } finally {
      deleteQuietly(dataDir);
    }
    final var origin = Webview.assetUrl("app", "/").replaceAll("/$", "");
    assertEquals("[\"" + origin + "\",42,7,\"v\",404,true]", report.get().replace(" ", ""));
  }

  @Test
  void assetSchemeIsChecked() {
    final var builder = Webview.builder();
    assertThrows(IllegalArgumentException.class, () -> builder.assets("https", _ -> null));
    assertThrows(IllegalArgumentException.class, () -> builder.assets("App", _ -> null));
    builder.assets("app", _ -> null);
    assertThrows(IllegalArgumentException.class, () -> builder.assets("app", _ -> null));
  }

  /** Best effort: the web process can still hold files in {@code dir} for a moment. */
  private static void deleteQuietly(Path dir) {
    try (var paths = Files.walk(dir)) {
      paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    } catch (final IOException ignored) {
    }
  }
}

package io.avaje.webview.windows;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import module java.base;

import org.jspecify.annotations.Nullable;

import io.avaje.webview.Webview;
import io.avaje.webview.WebviewBase;
import io.avaje.webview.WindowSize;
import io.avaje.webview.assets.AssetHandler;

/**
 * Windows WebView2 implementation.
 *
 * <p>Three Win32 windows are created (main, widget and message-only), and a single COM object
 * serves as both the environment and the controller completion handler, the way the upstream
 * webview2_com_handler does. Init work runs from msgWndProc rather than from the COM callbacks
 * themselves, so the nested pump that waits on AddScriptToExecuteOnDocumentCreated has a clean
 * stack to run on.
 */
public final class Win32WebView extends WebviewBase {

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  private static final String EDGE_RELEASE_GUID = "{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}";
  private static final String EDGE_UPDATE_KEY =
      "SOFTWARE\\Microsoft\\EdgeUpdate\\ClientState\\" + EDGE_RELEASE_GUID;

  private static final MethodHandle CREATE_ENV_FN;
  private static final boolean USE_LOADER_DLL;

  static {
    MethodHandle fn = null;
    var loaderDll = false;

    try {
      final var lib = SymbolLookup.libraryLookup("WebView2Loader.dll", Arena.global());
      fn =
          Linker.nativeLinker()
              .downcallHandle(
                  lib.find("CreateCoreWebView2EnvironmentWithOptions").orElseThrow(),
                  FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
      loaderDll = true;
    } catch (final Exception ignored) {
    }

    if (fn == null) {
      final var ebWebViewPath = findEbWebViewFromRegistry();
      if (ebWebViewPath != null) {
        try (var a = Arena.ofConfined()) {
          final var hLib =
              (MemorySegment)
                  Win32.LoadLibraryW.invokeExact(
                      a.allocateFrom(ebWebViewPath, StandardCharsets.UTF_16LE));
          if (hLib.address() != 0) {
            final var fnAddr =
                (MemorySegment)
                    Win32.GetProcAddress.invokeExact(
                        hLib, a.allocateFrom("CreateWebViewEnvironmentWithOptionsInternal"));
            if (fnAddr.address() != 0) {
              fn =
                  Linker.nativeLinker()
                      .downcallHandle(
                          fnAddr,
                          FunctionDescriptor.of(
                              JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
            }
          }
        } catch (final Throwable ignored) {
        }
      }
    }

    if (fn == null) {
      throw new UnsatisfiedLinkError(
          "WebView2 not available - install Microsoft Edge or the WebView2 Runtime");
    }
    CREATE_ENV_FN = fn;
    USE_LOADER_DLL = loaderDll;
  }

  private static String findEbWebViewFromRegistry() {
    final var osArch = System.getProperty("os.arch", "");
    final var arch =
        "amd64".equals(osArch) || "x86_64".equals(osArch)
            ? "x64"
            : "x86".equals(osArch) || "i386".equals(osArch) ? "x86" : "arm64";
    for (final long root : new long[] {Win32.HKEY_LOCAL_MACHINE, Win32.HKEY_CURRENT_USER}) {
      final var ebWebView = Win32.regQueryString(root, EDGE_UPDATE_KEY, "EBWebView");
      if (ebWebView == null) {
        continue;
      }
      var p = ebWebView;
      if (!p.endsWith("\\") && !p.endsWith("/")) {
        p += "\\";
      }
      return p + "EBWebView\\" + arch + "\\EmbeddedBrowserWebView.dll";
    }
    return null;
  }

  private static final String POST_FN =
      "function(message){return window.chrome.webview.postMessage(message);}";

  private volatile boolean windowDestroyed;

  /** The thread that built this window. Win32 delivers its messages only to that thread. */
  private final Thread uiThread = Thread.currentThread();

  private final Arena arenaStubs = Arena.ofShared();

  /** References WebView2 holds on this window's COM handlers, all of them together. */
  private final AtomicInteger handlerRefs = new AtomicInteger();

  /**
   * Closed windows whose stubs aren't freed yet. WebView2 lets go of its handlers some time after
   * the window is gone, and calling a freed stub would crash the JVM.
   */
  private static final Queue<Win32WebView> retired = new ConcurrentLinkedQueue<>();

  private volatile MemorySegment hwnd, hwndMsg, hwndWidget;

  private volatile ComController controller;
  private volatile ComWebView2 webView2;

  /** The {@code ICoreWebView2Environment*}, kept only when there are assets to serve. */
  private MemorySegment environment = MemorySegment.NULL;

  /**
   * Tells the init pump in {@link #embedWebView2} to stop. Set by {@code doInitTasks} or by any
   * error path along the way, and volatile because the write comes from the COM callback thread.
   */
  private volatile boolean webviewReady;

  /** The HRESULT that stopped initialization, or 0. */
  private int initError;

  private volatile boolean closed;
  private boolean debugMode;

  private final List<String> scriptIds = new ArrayList<>();
  // Pairs each nativeAddUserScript call with its completion, in submission order.
  private final ConcurrentLinkedQueue<Runnable> scriptDoneCallbacks = new ConcurrentLinkedQueue<>();

  private volatile int minW, minH, maxW, maxH;
  private int parentOffsetX, parentOffsetY;
  private volatile boolean firstNavigationDone;

  /** False until listeners had a chance to register, so the initial size reaches them. */
  private boolean reportResizes;

  // Main frame navigation state, only touched on the UI thread.
  private final Set<Long> blockedNavigations = new HashSet<>();
  private long startedNavigation;
  private String startedUrl = "";
  private String loadedUrl = "";

  private volatile boolean fullscreenActive;
  private int savedStyle;
  private final int[] savedRect = new int[4];

  @SuppressWarnings("unused")
  private int currentDpi = Win32.DEFAULT_DPI;

  /**
   * Cross-thread dispatch queue. Anything added here is drained on the UI thread by {@code
   * msgWndProc} on the next {@link Win32#WM_APP}, unless a nested pump is running.
   */
  private final ConcurrentLinkedQueue<Runnable> pending = new ConcurrentLinkedQueue<>();

  /**
   * Re-entrant pump nesting depth, raised to 1 while {@link #nativeAddUserScript} waits for an
   * {@code AddScriptToExecuteOnDocumentCreated} completion. Above zero, {@code msgWndProc} leaves
   * {@link #pending} alone, since such a pump only waits on COM completions, and those arrive over
   * IPC rather than as WM_APP.
   */
  private int nestedPumpDepth = 0;

  // One COM object for both the env and ctrl callbacks, dispatched on ctrlPhase.
  private MemorySegment combinedHandler;

  /**
   * Which phase the combined COM handler is in: {@code false} while the environment completion is
   * outstanding, {@code true} from the {@code CreateCoreWebView2Controller} call onwards.
   */
  private volatile boolean ctrlPhase;

  // WndProc upcall stubs
  private MemorySegment mainWndProcStub, msgWndProcStub, widgetWndProcStub;
  private MemorySegment cachedQI, cachedAddRef, cachedRelease;

  public Win32WebView(
      boolean debug,
      boolean redirectConsole,
      int width,
      int height,
      boolean borderless,
      boolean outline,
      boolean transparent,
      MemorySegment parentWindow,
      boolean moveParentWithChild,
      Map<String, AssetHandler> assetHandlers,
      @Nullable Path dataDirectory) {
    super(
        redirectConsole,
        borderless,
        outline,
        transparent,
        parentWindow,
        moveParentWithChild,
        assetHandlers,
        dataDirectory);
    freeRetired();
    Win32.coInitialize();
    Win32.enablePerMonitorDpiAwareness();
    buildWndProcStubs();
    createWindows();
    if (this.parentWindow.address() != 0) {
      Win32.enableWindow(this.parentWindow, false);
    }
    embedWebView2(debug);
    setSizeImpl(width, height);
    Win32.centerWindow(hwnd, this.parentWindow);
    if (moveParentWithChild && this.parentWindow.address() != 0) {
      try (var a = Arena.ofConfined()) {
        final var cr = a.allocate(Win32.RECT_LAYOUT);
        final var pr = a.allocate(Win32.RECT_LAYOUT);
        final var _ = (int) Win32.GetWindowRect.invokeExact(hwnd, cr);
        final var _ = (int) Win32.GetWindowRect.invokeExact(this.parentWindow, pr);
        parentOffsetX = pr.get(JAVA_INT, 0) - cr.get(JAVA_INT, 0);
        parentOffsetY = pr.get(JAVA_INT, 4) - cr.get(JAVA_INT, 4);
      } catch (final Throwable t) {
        throw new RuntimeException(t);
      }
    }
    // Runs once a message loop is going, after the caller has added its listeners.
    dispatchImpl(
        () -> {
          reportResizes = true;
          final var size = getSizeImpl();
          fireResized(size.width(), size.height());
        });
  }

  @Override
  public void run() {
    pumpLoop(() -> windowDestroyed);
    if (windowDestroyed) {
      // Drops any queued WM_APP, which would otherwise reach msgWndProc after it is freed.
      final var messageWindow = hwndMsg;
      hwndMsg = MemorySegment.NULL;
      try {
        final var _ = (int) Win32.DestroyWindow.invokeExact(messageWindow);
      } catch (final Throwable t) {
        throw new RuntimeException(t);
      }
      retired.add(this);
    }
    freeRetired();
  }

  /** Frees the stubs of closed windows that WebView2 no longer refers to. */
  private static void freeRetired() {
    retired.removeIf(
        window -> {
          if (window.handlerRefs.get() > 0) {
            return false;
          }
          window.arenaStubs.close();
          return true;
        });
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    dispatchImpl(this::doClose);
  }

  private void doClose() {
    if (hwnd != null && hwnd.address() != 0) {
      try {
        final var _ = (int) Win32.ShowWindow.invokeExact(hwnd, Win32.SW_HIDE);
      } catch (final Throwable ignored) {
      }
    }
    if (controller != null) {
      controller.close();
    }
    Win32.release(environment);
    environment = MemorySegment.NULL;
    if (hwnd != null && hwnd.address() != 0) {
      try {
        final var _ = (int) Win32.DestroyWindow.invokeExact(hwnd);
      } catch (final Throwable ignored) {
      }
    }
    if (parentWindow.address() != 0) {
      Win32.enableWindow(parentWindow, true);
      Win32.setForegroundWindow(parentWindow);
    }
  }

  @Override
  public MemorySegment nativeWindowPointer() {
    return hwnd != null ? hwnd : MemorySegment.NULL;
  }

  @Override
  protected void navigateImpl(String url) {
    webView2.navigate(url);
  }

  @Override
  protected String getPageUrlImpl() {
    // WebView2 reports an empty source for data: pages.
    final var source = webView2.getSource();
    return source.isEmpty() ? loadedUrl : source;
  }

  @Override
  protected void setUserAgentImpl(String userAgent) {
    final var settings = webView2.getSettings();
    if (settings == null) {
      return;
    }
    try {
      settings.putUserAgent(userAgent);
    } finally {
      settings.release();
    }
  }

  @Override
  protected void setContentProtectionImpl(boolean enabled) {
    final int affinity = enabled ? Win32.WDA_EXCLUDEFROMCAPTURE : Win32.WDA_NONE;
    if (!Win32.setWindowDisplayAffinity(hwnd, affinity)) {
      throw new IllegalStateException("SetWindowDisplayAffinity failed");
    }
  }

  @Override
  protected void setTitleImpl(String title) {
    Win32.setWindowText(hwnd, title);
  }

  @Override
  protected void setSizeImpl(int width, int height) {
    try {
      final var frame = Win32.frameSize(hwnd, width, height);
      currentDpi = (int) Win32.GetDpiForWindow.invokeExact(hwnd);
      final var _ =
          (int)
              Win32.SetWindowPos.invokeExact(
                  hwnd,
                  MemorySegment.NULL,
                  0,
                  0,
                  frame[0],
                  frame[1],
                  Win32.SWP_NOZORDER
                      | Win32.SWP_NOACTIVATE
                      | Win32.SWP_NOMOVE
                      | Win32.SWP_FRAMECHANGED);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  @Override
  protected void setMinSizeImpl(int width, int height) {
    minW = width;
    minH = height;
  }

  @Override
  protected void setMaxSizeImpl(int width, int height) {
    maxW = width;
    maxH = height;
  }

  @Override
  protected void disableMaximizeImpl() {
    try {
      final var style = (int) Win32.GetWindowLong.invokeExact(hwnd, Win32.GWL_STYLE);
      final var _ =
          (int)
              Win32.SetWindowLong.invokeExact(hwnd, Win32.GWL_STYLE, style & ~Win32.WS_MAXIMIZEBOX);
      final var _ =
          (int)
              Win32.SetWindowPos.invokeExact(
                  hwnd,
                  MemorySegment.NULL,
                  0,
                  0,
                  0,
                  0,
                  Win32.SWP_NOMOVE
                      | Win32.SWP_NOSIZE
                      | Win32.SWP_NOZORDER
                      | Win32.SWP_NOACTIVATE
                      | Win32.SWP_FRAMECHANGED);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  @Override
  protected void setFixedSizeImpl(int width, int height) {
    try {
      final var style = (int) Win32.GetWindowLong.invokeExact(hwnd, Win32.GWL_STYLE);
      final var _ =
          (int)
              Win32.SetWindowLong.invokeExact(
                  hwnd, Win32.GWL_STYLE, style & ~(Win32.WS_THICKFRAME | Win32.WS_MAXIMIZEBOX));
      final var frame = Win32.frameSize(hwnd, width, height);
      final var _ =
          (int)
              Win32.SetWindowPos.invokeExact(
                  hwnd,
                  MemorySegment.NULL,
                  0,
                  0,
                  frame[0],
                  frame[1],
                  Win32.SWP_NOZORDER
                      | Win32.SWP_NOACTIVATE
                      | Win32.SWP_NOMOVE
                      | Win32.SWP_FRAMECHANGED);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  @Override
  protected void setHtmlImpl(String html) {
    webView2.navigateToString(html);
  }

  @Override
  protected void evalImpl(String js) {
    if (closed) {
      return;
    }
    webView2.executeScript(js);
  }

  @Override
  protected boolean onUIThread() {
    return Thread.currentThread() == uiThread;
  }

  @Override
  protected void dispatchImpl(Runnable r) {
    pending.add(r);
    final var messageWindow = hwndMsg;
    if (messageWindow != null && messageWindow.address() != 0) {
      try {
        final var _ = (int) Win32.PostMessageW.invokeExact(messageWindow, Win32.WM_APP, 0L, 0L);
      } catch (final Throwable t) {
        throw new RuntimeException(t);
      }
    }
  }

  @Override
  protected void nativeAddUserScript(String js) {
    final boolean[] done = {false};
    scriptDoneCallbacks.add(() -> done[0] = true);
    final var handler = buildScriptAddedHandler();
    final var hr = webView2.addScriptToExecuteOnDocumentCreated(js, handler);
    if (hr == 0) {
      nestedPumpDepth++;
      try {
        pumpLoop(() -> done[0]);
      } finally {
        nestedPumpDepth--;
      }
    } else {
      scriptDoneCallbacks.poll();
    }
  }

  @Override
  protected void nativeRemoveAllUserScripts() {
    for (final String id : scriptIds) webView2.removeScriptToExecuteOnDocumentCreated(id);
    scriptIds.clear();
  }

  @Override
  public void setDarkAppearance(boolean dark) {
    dispatchImpl(() -> Win32.applyDarkMode(hwnd, dark));
  }

  @Override
  public Webview maximizeWindow() {
    dispatchImpl(() -> Win32.showWindow(hwnd, Win32.SW_MAXIMIZE));
    return this;
  }

  @Override
  public Webview unmaximizeWindow() {
    dispatchImpl(() -> Win32.showWindow(hwnd, Win32.SW_RESTORE));
    return this;
  }

  @Override
  public boolean isMaximized() {
    return Win32.isZoomed(hwnd);
  }

  @Override
  public Webview fullscreen() {
    dispatchImpl(
        () -> {
          if (!fullscreenActive) {
            // Remember the style and bounds so exitFullscreen() can put them back.
            try (var a = Arena.ofConfined()) {
              savedStyle = (int) Win32.GetWindowLong.invokeExact(hwnd, Win32.GWL_STYLE);
              final var rect = a.allocate(Win32.RECT_LAYOUT);
              final var _ = (int) Win32.GetWindowRect.invokeExact(hwnd, rect);
              for (var i = 0; i < 4; i++) {
                savedRect[i] = rect.get(JAVA_INT, i * 4L);
              }
            } catch (final Throwable t) {
              throw new RuntimeException(t);
            }
          }
          Win32.fullscreen(hwnd);
          fullscreenActive = true;
        });
    return this;
  }

  @Override
  protected void exitFullscreenImpl() {
    if (!fullscreenActive) {
      return;
    }
    fullscreenActive = false;
    try {
      final var _ = (int) Win32.SetWindowLong.invokeExact(hwnd, Win32.GWL_STYLE, savedStyle);
      final var _ =
          (int)
              Win32.SetWindowPos.invokeExact(
                  hwnd,
                  MemorySegment.NULL,
                  savedRect[0],
                  savedRect[1],
                  savedRect[2] - savedRect[0],
                  savedRect[3] - savedRect[1],
                  Win32.SWP_NOZORDER | Win32.SWP_FRAMECHANGED);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  @Override
  protected boolean isFullscreenImpl() {
    return fullscreenActive;
  }

  @Override
  protected void showWindowImpl() {
    if (firstNavigationDone) {
      revealWindow();
    }
  }

  @Override
  protected void hideWindowImpl() {
    if (firstNavigationDone) {
      Win32.showWindow(hwnd, Win32.SW_HIDE);
    }
  }

  @Override
  protected void restoreWindowImpl() {
    if (Win32.isIconic(hwnd)) {
      Win32.showWindow(hwnd, Win32.SW_RESTORE);
    }
  }

  @Override
  protected boolean isMinimizedImpl() {
    return Win32.isIconic(hwnd);
  }

  @Override
  protected void focusWindowImpl() {
    restoreWindowImpl();
    Win32.setForegroundWindow(hwnd);
    focusWebView2();
  }

  @Override
  protected WindowSize getSizeImpl() {
    try (var a = Arena.ofConfined()) {
      final var rect = Win32.getClientRect(hwnd, a);
      return new WindowSize(
          toLogical(rect.get(JAVA_INT, 8) - rect.get(JAVA_INT, 0)),
          toLogical(rect.get(JAVA_INT, 12) - rect.get(JAVA_INT, 4)));
    }
  }

  @Override
  public Webview minimizeWindow() {
    dispatchImpl(() -> Win32.showWindow(hwnd, Win32.SW_MINIMIZE));
    return this;
  }

  @Override
  protected void startWindowDragImpl() {
    Win32.startWindowDrag(hwnd);
  }

  @Override
  public void setIcon(Path path) {
    final var name = path.getFileName().toString();
    if (!name.endsWith(".ico")) {
      throw new IllegalStateException("Win32 setIcon requires a .ico file, got: " + name);
    }
    dispatchImpl(() -> Win32.setIcon(hwnd, path));
  }

  /**
   * Creates the upcall stubs for the three WndProc callbacks in {@link #arenaStubs}. Has to run
   * before {@link #createWindows}, which puts them in the {@code lpfnWndProc} field of each {@code
   * WNDCLASSEXW}.
   */
  private void buildWndProcStubs() {
    final var linker = Linker.nativeLinker();
    final var fd = FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_LONG, JAVA_LONG);
    try {
      final var lookup = MethodHandles.lookup();
      mainWndProcStub =
          linker.upcallStub(
              lookup
                  .findVirtual(
                      Win32WebView.class,
                      "mainWndProc",
                      MethodType.methodType(
                          long.class, MemorySegment.class, int.class, long.class, long.class))
                  .bindTo(this),
              fd,
              arenaStubs);
      msgWndProcStub =
          linker.upcallStub(
              lookup
                  .findVirtual(
                      Win32WebView.class,
                      "msgWndProc",
                      MethodType.methodType(
                          long.class, MemorySegment.class, int.class, long.class, long.class))
                  .bindTo(this),
              fd,
              arenaStubs);
      widgetWndProcStub =
          linker.upcallStub(
              lookup
                  .findVirtual(
                      Win32WebView.class,
                      "widgetWndProc",
                      MethodType.methodType(
                          long.class, MemorySegment.class, int.class, long.class, long.class))
                  .bindTo(this),
              fd,
              arenaStubs);
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * WndProc for the main (top-level) window. Handles:
   *
   * <ul>
   *   <li>{@link Win32#WM_DESTROY}: decrements open-window count; posts {@code WM_QUIT} when the
   *       last window is destroyed.
   *   <li>{@link Win32#WM_CLOSE}: delegates to {@link #close()}.
   *   <li>{@link Win32#WM_SIZE}: resizes the widget child window to match the new client area.
   *   <li>{@link Win32#WM_ACTIVATE}: moves WebView2 focus to the controller on activation.
   *   <li>{@link Win32#WM_GETMINMAXINFO}: enforces min/max size constraints.
   *   <li>{@link Win32#WM_SETTINGCHANGE}: re-applies dark mode when the system color scheme changes
   *       ({@code ImmersiveColorSet} area).
   * </ul>
   */
  @SuppressWarnings("unused")
  public long mainWndProc(MemorySegment hWnd, int msg, long wParam, long lParam) {
    switch (msg) {
      case Win32.WM_DESTROY -> {
        windowDestroyed = true;
        return 0;
      }
      case Win32.WM_CLOSE -> { // User close
        if (fireCloseRequested()) {
          close();
        }
        return 0;
      }
      case Win32.WM_SIZE -> {
        resizeWidget(hWnd);
        if (reportResizes && wParam != Win32.SIZE_MINIMIZED) {
          final var width = (int) (lParam & 0xFFFF);
          final var height = (int) ((lParam >> 16) & 0xFFFF);
          fireResized(toLogical(width), toLogical(height));
        }
        return 0;
      }
      case Win32.WM_ACTIVATE -> {
        final var active = (int) (wParam & 0xFFFF) != Win32.WA_INACTIVE;
        if (active) {
          focusWebView2();
        }
        fireFocusChanged(active);
        return 0;
      }
      case Win32.WM_GETMINMAXINFO -> {
        applyMinMaxInfo(lParam);
        return 0;
      }
      case Win32.WM_SETTINGCHANGE -> {
        if (lParam != 0) {
          try {
            final var area =
                MemorySegment.ofAddress(lParam)
                    .reinterpret(256 * 2)
                    .getString(0, StandardCharsets.UTF_16LE);
            if ("ImmersiveColorSet".equals(area)) {
              Win32.applyDarkMode(hWnd, isDarkTheme());
            }
          } catch (final Exception ignored) {
          }
        }
        return 0;
      }
      case Win32.WM_MOVING -> {
        if (moveParentWithChild && parentWindow.address() != 0) {
          final var r = MemorySegment.ofAddress(lParam).reinterpret(16);
          final int newLeft = r.get(JAVA_INT, 0);
          final int newTop = r.get(JAVA_INT, 4);
          try {
            final var _ =
                (int)
                    Win32.SetWindowPos.invokeExact(
                        parentWindow,
                        MemorySegment.NULL,
                        newLeft + parentOffsetX,
                        newTop + parentOffsetY,
                        0,
                        0,
                        Win32.SWP_NOSIZE | Win32.SWP_NOZORDER | Win32.SWP_NOACTIVATE);
          } catch (final Throwable ignored) {
          }
        }
      }
      case Win32.WM_NCCALCSIZE -> {
        if (borderless && wParam == 1L) {
          if (outline) {
            // Outline mode drops the title bar but keeps the side and bottom borders.
            final var ncp = MemorySegment.ofAddress(lParam).reinterpret(48);
            final var windowTop = ncp.get(JAVA_INT, 4); // rgrc[0].top = window top
            try {
              final var _ = (long) Win32.DefWindowProcW.invokeExact(hWnd, msg, wParam, lParam);
            } catch (final Throwable ignored) {
            }
            // Put top back so the client area reaches the top of the window with no title bar
            // gap, leaving the computed left/right/bottom to keep the visible border pixels.
            ncp.set(JAVA_INT, 4, windowTop);
          }
          // Plain borderless swallows the whole non-client area, which loses the title bar and
          // borders but keeps the WS_OVERLAPPEDWINDOW behaviour: taskbar button, minimize,
          // maximize, restore, snapping and DPI handling.
          return 0L;
        }
      }
      case Win32.WM_DPICHANGED -> {
        // lParam already holds the rect scaled for the new DPI.
        final var suggested = MemorySegment.ofAddress(lParam).reinterpret(16);
        final var left = suggested.get(JAVA_INT, 0);
        final var top = suggested.get(JAVA_INT, 4);
        final var right = suggested.get(JAVA_INT, 8);
        final var bottom = suggested.get(JAVA_INT, 12);
        try {
          final var _ =
              (int)
                  Win32.SetWindowPos.invokeExact(
                      hWnd,
                      MemorySegment.NULL,
                      left,
                      top,
                      right - left,
                      bottom - top,
                      Win32.SWP_NOACTIVATE | Win32.SWP_NOZORDER);
        } catch (final Throwable t) {
          throw new RuntimeException(t);
        }
        currentDpi = (int) (wParam >>> 16);
        return 0;
      }
    }
    try {
      return (long) Win32.DefWindowProcW.invokeExact(hWnd, msg, wParam, lParam);
    } catch (final Throwable t) {
      return 0;
    }
  }

  /**
   * WndProc for the message-only window ({@code HWND_MESSAGE} parent). Handles {@link Win32#WM_APP}
   * by draining the {@link #pending} queue on the UI thread.
   *
   * <p>Inside {@link #nativeAddUserScript}'s nested pump ({@link #nestedPumpDepth} above zero)
   * pending tasks are deliberately left alone; that pump is only waiting on COM completions, which
   * come over WebView2's IPC.
   */
  @SuppressWarnings("unused")
  public long msgWndProc(MemorySegment hWnd, int msg, long wParam, long lParam) {
    if (msg == Win32.WM_APP) {
      // Tasks stay queued through a nested pump and get picked up once the outer pump sees a
      // WM_APP at depth 0.
      if (nestedPumpDepth == 0) {
        Runnable r;
        while ((r = pending.poll()) != null) r.run();
      }
      return 0;
    }
    try {
      return (long) Win32.DefWindowProcW.invokeExact(hWnd, msg, wParam, lParam);
    } catch (final Throwable t) {
      return 0;
    }
  }

  /**
   * WndProc for the WebView2 widget (child) window. Handles {@link Win32#WM_SIZE} by updating the
   * WebView2 controller bounds to fill the new client area.
   */
  @SuppressWarnings("unused")
  public long widgetWndProc(MemorySegment hWnd, int msg, long wParam, long lParam) {
    if (msg == Win32.WM_SIZE) {
      resizeWebView2(hWnd);
      return 0;
    }
    try {
      return (long) Win32.DefWindowProcW.invokeExact(hWnd, msg, wParam, lParam);
    } catch (final Throwable t) {
      return 0;
    }
  }

  /**
   * Creates the three Win32 windows required by the WebView2 embedding model:
   *
   * <ol>
   *   <li>Main window: top-level, visible, owns the title bar and chrome.
   *   <li>Widget window: {@code WS_CHILD} of main; hosts the WebView2 controller.
   *   <li>Message-only window: {@code HWND_MESSAGE} parent; receives {@link Win32#WM_APP} for
   *       cross-thread dispatch.
   * </ol>
   *
   * Each window registers its own class, named with {@link System#identityHashCode} so several
   * windows can exist at once.
   */
  private void createWindows() {
    try (var a = Arena.ofConfined()) {
      final var hInstance = Win32.getModuleHandle();

      final var mainCls = "AvajeWebView_" + System.identityHashCode(this);
      registerClass(a, hInstance, mainCls, mainWndProcStub);
      hwnd =
          (MemorySegment)
              Win32.CreateWindowExW.invokeExact(
                  transparent ? Win32.WS_EX_NOREDIRECTBITMAP : 0,
                  a.allocateFrom(mainCls, StandardCharsets.UTF_16LE),
                  a.allocateFrom("", StandardCharsets.UTF_16LE),
                  Win32.WS_OVERLAPPEDWINDOW,
                  Win32.CW_USEDEFAULT,
                  Win32.CW_USEDEFAULT,
                  0,
                  0,
                  parentWindow,
                  MemorySegment.NULL,
                  hInstance,
                  MemorySegment.NULL);
      if (hwnd == null || hwnd.address() == 0) {
        throw new RuntimeException("CreateWindowExW (main) failed");
      }

      final var widgetCls = "AvajeWebView_Widget_" + System.identityHashCode(this);
      registerClass(a, hInstance, widgetCls, widgetWndProcStub);
      hwndWidget =
          (MemorySegment)
              Win32.CreateWindowExW.invokeExact(
                  transparent
                      ? (0x10000 | Win32.WS_EX_NOREDIRECTBITMAP) /* WS_EX_CONTROLPARENT */
                      : 0x10000 /* WS_EX_CONTROLPARENT */,
                  a.allocateFrom(widgetCls, StandardCharsets.UTF_16LE),
                  MemorySegment.NULL,
                  Win32.WS_CHILD,
                  0,
                  0,
                  0,
                  0,
                  hwnd,
                  MemorySegment.NULL,
                  hInstance,
                  MemorySegment.NULL);
      if (hwndWidget == null || hwndWidget.address() == 0) {
        throw new RuntimeException("CreateWindowExW (widget) failed");
      }

      final var msgCls = "AvajeWebView_Msg_" + System.identityHashCode(this);
      registerClass(a, hInstance, msgCls, msgWndProcStub);
      hwndMsg =
          (MemorySegment)
              Win32.CreateWindowExW.invokeExact(
                  0,
                  a.allocateFrom(msgCls, StandardCharsets.UTF_16LE),
                  MemorySegment.NULL,
                  0,
                  0,
                  0,
                  0,
                  0,
                  MemorySegment.ofAddress(-3L) /* HWND_MESSAGE */,
                  MemorySegment.NULL,
                  hInstance,
                  MemorySegment.NULL);
      if (hwndMsg == null || hwndMsg.address() == 0) {
        throw new RuntimeException("CreateWindowExW (message) failed");
      }

    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  /**
   * Registers a Win32 window class with the given WndProc stub. The 80-byte {@code WNDCLASSEXW} is
   * filled by offset rather than through a named layout, since it is written once and never read
   * back.
   */
  private static void registerClass(
      Arena a, MemorySegment hInstance, String cls, MemorySegment proc) {
    final var wce = a.allocate(80);
    wce.set(JAVA_INT, 0, 80);
    wce.set(JAVA_INT, 4, 0x0003); // CS_HREDRAW | CS_VREDRAW
    wce.set(ADDRESS, 8, proc);
    wce.set(JAVA_INT, 16, 0);
    wce.set(JAVA_INT, 20, 0);
    wce.set(ADDRESS, 24, hInstance);
    wce.set(ADDRESS, 32, MemorySegment.NULL);
    wce.set(ADDRESS, 40, MemorySegment.NULL);
    wce.set(ADDRESS, 48, MemorySegment.NULL);
    wce.set(ADDRESS, 56, MemorySegment.NULL);
    wce.set(ADDRESS, 64, a.allocateFrom(cls, StandardCharsets.UTF_16LE));
    wce.set(ADDRESS, 72, MemorySegment.NULL);
    try {
      final var _ = (short) Win32.RegisterClassExW.invokeExact(wce);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  private void embedWebView2(boolean debug) {
    debugMode = debug;
    combinedHandler = buildCombinedHandler();
    try {
      final String userData;
      if (dataDirectory != null) {
        Files.createDirectories(dataDirectory);
        userData = dataDirectory.toString();
      } else {
        final var appData = System.getenv("APPDATA");
        userData =
            (appData == null ? System.getProperty("user.home") : appData)
                + "\\avaje-webview"
                + schemeSuffix();
      }
      final var options =
          assetHandlers.isEmpty()
              ? MemorySegment.NULL
              : ComEnvironmentOptions.forSchemes(assetHandlers.keySet());
      int hr;
      if (USE_LOADER_DLL) {
        try (var a = Arena.ofConfined()) {
          hr =
              (int)
                  CREATE_ENV_FN.invokeExact(
                      MemorySegment.NULL,
                      a.allocateFrom(userData, StandardCharsets.UTF_16LE),
                      options,
                      combinedHandler);
        }
      } else {
        try (var a = Arena.ofConfined()) {
          hr =
              (int)
                  CREATE_ENV_FN.invokeExact(
                      1 /* isBuiltin */,
                      0 /* installed */,
                      a.allocateFrom(userData, StandardCharsets.UTF_16LE),
                      options,
                      combinedHandler);
        }
      }
      if (hr != 0) {
        throw new RuntimeException(
            "CreateCoreWebView2Environment failed: " + describeInitError(hr));
      }
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }

    // Runs until the deferred init task in msgWndProc has done settings, scripts and show. That
    // task calls nativeAddUserScript, which needs a running pump underneath it to receive the
    // AddScriptToExecuteOnDocumentCreated completions.
    pumpLoop(() -> webviewReady);
    if (webView2 == null) {
      throw new RuntimeException("WebView2 initialization failed: " + describeInitError(initError));
    }
  }

  /**
   * Sets the default data directory apart by asset schemes, as WebView2 refuses to open one that is
   * in use with different schemes.
   */
  private String schemeSuffix() {
    return assetHandlers.isEmpty()
        ? ""
        : "-" + String.join(",", new TreeSet<>(assetHandlers.keySet()));
  }

  private static String describeInitError(int hr) {
    final var code = "0x" + Integer.toHexString(hr);
    return hr == Win32.HRESULT_INVALID_STATE
        ? code + ", the data directory is in use by a window with different asset schemes"
        : code;
  }

  private MemorySegment buildCombinedHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onCombinedInvoke",
                  MethodType.methodType(
                      int.class, MemorySegment.class, int.class, MemorySegment.class))
              .bindTo(this);
      return buildComObject(
          Linker.nativeLinker()
              .upcallStub(
                  mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), arenaStubs));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Called by WebView2 for both CreateCoreWebView2EnvironmentCompletedHandler::Invoke and
   * CreateCoreWebView2ControllerCompletedHandler::Invoke, split apart on {@link #ctrlPhase}.
   */
  @SuppressWarnings("unused")
  public int onCombinedInvoke(MemorySegment self, int hr, MemorySegment ptr) {
    if (!ctrlPhase) {
      return onEnvCompleted(hr, ptr);
    }
    return onCtrlCompleted(hr, ptr);
  }

  private int onEnvCompleted(int hr, MemorySegment env) {
    if (hr != 0) {
      initError = hr;
      webviewReady = true;
      return hr;
    }
    if (!assetHandlers.isEmpty()) {
      nativeAddRef(env);
      environment = env;
    }
    // The same object serves as the ctrl handler: QI hands back self for whatever interface
    // WebView2 asks about, including ICoreWebView2CreateCoreWebView2ControllerCompletedHandler.
    ctrlPhase = true;
    final var createCtrl = Win32.vtableFn(env, 3);
    try {
      final var mh =
          Linker.nativeLinker()
              .downcallHandle(
                  createCtrl, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
      final var createHr = (int) mh.invokeExact(env, hwndWidget, combinedHandler);
      if (createHr != 0) {
        initError = createHr;
        webviewReady = true;
      }
    } catch (final Throwable t) {
      webviewReady = true;
      throw new RuntimeException(t);
    }
    return 0;
  }

  private int onCtrlCompleted(int hr, MemorySegment ctrlPtr) {
    if (hr != 0) {
      initError = hr;
      webviewReady = true;
      return hr;
    }

    // WebView2 drops its reference when this callback returns, which frees the controller and
    // leaves every later call failing with 0x8007139f.
    nativeAddRef(ctrlPtr);

    controller = new ComController(ctrlPtr);
    final var wv2Ptr = controller.getCoreWebView2();
    if (wv2Ptr.address() == 0 || (wv2Ptr.address() & 7) != 0) {
      webviewReady = true;
      return -1;
    }
    webView2 = new ComWebView2(wv2Ptr);

    // Safe to do from inside the controller callback, these are local COM calls with no IPC.
    addWebMessageHandler();
    addPermissionHandler();
    addProcessFailedHandler();
    addNavigationStartingHandler();
    addNewWindowHandler();
    if (!assetHandlers.isEmpty()) {
      addAssetHandler();
    }

    // Settings, scripts, resize and show all need IPC, so they wait for msgWndProc to run them
    // on a stack that isn't inside a WebView2 callback.
    pending.add(this::doInitTasks);
    try {
      final var _ = (int) Win32.PostMessageW.invokeExact(hwndMsg, Win32.WM_APP, 0L, 0L);
    } catch (final Throwable ignored) {
    }

    return 0;
  }

  /** Runs from msgWndProc, under the init pump, once the controller callback has returned. */
  private void doInitTasks() {
    applySettings(debugMode);
    Win32.applyDarkMode(hwnd, isDarkTheme());
    if (transparent) {
      applyTransparency();
    }
    setupJsBridge(POST_FN); // nativeAddUserScript nests a pump, which is fine from msgWndProc
    resizeWidget(hwnd);
    try {
      final var _ = controller.putIsVisible(true);
      final var _ = (int) Win32.ShowWindow.invokeExact(hwndWidget, Win32.SW_SHOW);
      final var _ = (int) Win32.UpdateWindow.invokeExact(hwndWidget);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
    addNavigationCompletedHandler();
    webviewReady = true; // lets the embedWebView2 pump exit
  }

  private void addNavigationCompletedHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onNavigationCompleted",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(this);
      final var _ =
          webView2.addNavigationCompleted(
              buildComObject(
                  Linker.nativeLinker()
                      .upcallStub(
                          mh,
                          FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS),
                          arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("unused")
  public int onNavigationCompleted(MemorySegment self, MemorySegment sender, MemorySegment args) {
    // ICoreWebView2NavigationCompletedEventArgs: vtable[5] get_NavigationId
    final var navigation = navigationId(args, 5);
    if (blockedNavigations.remove(navigation)) {
      // Cancelling a navigation completes it too, but no page was loaded.
      return 0;
    }
    if (navigation == startedNavigation) {
      loadedUrl = startedUrl;
    }
    if (!firstNavigationDone) {
      firstNavigationDone = true;
      if (visibleRequested) {
        revealWindow();
      }
    }
    firePageLoaded(getPageUrlImpl());
    return 0;
  }

  private void addNavigationStartingHandler() {
    try {
      final var type =
          MethodType.methodType(
              int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class);
      final var descriptor = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS);
      final var lookup = MethodHandles.lookup();
      final var linker = Linker.nativeLinker();
      final var main =
          lookup.findVirtual(Win32WebView.class, "onNavigationStarting", type).bindTo(this);
      final var frame =
          lookup.findVirtual(Win32WebView.class, "onFrameNavigationStarting", type).bindTo(this);
      webView2.addNavigationStarting(
          buildComObject(linker.upcallStub(main, descriptor, arenaStubs)));
      webView2.addFrameNavigationStarting(
          buildComObject(linker.upcallStub(frame, descriptor, arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  /** Handles NavigationStarting, for the main frame. */
  @SuppressWarnings("unused")
  public int onNavigationStarting(MemorySegment self, MemorySegment sender, MemorySegment args) {
    try {
      // ICoreWebView2NavigationStartingEventArgs: vtable[9] get_NavigationId
      final var navigation = navigationId(args, 9);
      final var url = argsUri(args);
      if (cancelIfBlocked(args, url)) {
        blockedNavigations.add(navigation);
      } else {
        startedNavigation = navigation;
        startedUrl = url;
      }
    } catch (final Throwable t) {
      log.log(ERROR, "NavigationStarting handler failed", t);
    }
    return 0;
  }

  /** Handles FrameNavigationStarting, for iframes. */
  @SuppressWarnings("unused")
  public int onFrameNavigationStarting(
      MemorySegment self, MemorySegment sender, MemorySegment args) {
    try {
      cancelIfBlocked(args, argsUri(args));
    } catch (final Throwable t) {
      log.log(ERROR, "FrameNavigationStarting handler failed", t);
    }
    return 0;
  }

  /**
   * Cancels the navigation through {@code put_Cancel} if an {@code onNavigate} check blocks it.
   *
   * @return whether it was blocked
   */
  private boolean cancelIfBlocked(MemorySegment args, String url) throws Throwable {
    if (fireNavigationRequested(url)) {
      return false;
    }
    // ICoreWebView2NavigationStartingEventArgs: vtable[8] put_Cancel
    final var putCancel =
        Win32.resolve(args, 8, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
    final var _ = (int) putCancel.invokeExact(args, 1);
    return true;
  }

  /** Reads {@code get_NavigationId}, whose vtable index differs between event arguments. */
  private static long navigationId(MemorySegment args, int idx) {
    try (var a = Arena.ofConfined()) {
      final var pId = a.allocate(JAVA_LONG);
      final var getId = Win32.resolve(args, idx, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
      final var _ = (int) getId.invokeExact(args, pId);
      return pId.get(JAVA_LONG, 0);
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  private void addNewWindowHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onNewWindowRequested",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(this);
      webView2.addNewWindowRequested(
          buildComObject(
              Linker.nativeLinker()
                  .upcallStub(
                      mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  /** Routes requests for the asset schemes to {@link WinAssets}. */
  private void addAssetHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  WinAssets.class,
                  "onRequested",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(new WinAssets(environment, this::serveAsset));
      webView2.addWebResourceRequested(
          buildComObject(
              Linker.nativeLinker()
                  .upcallStub(
                      mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
    for (final var scheme : assetHandlers.keySet()) {
      webView2.addWebResourceRequestedFilter(WinAssets.filter(scheme));
    }
  }

  /**
   * Marks every new window request handled without supplying a window, which makes WebView2 skip
   * its own popup, then hands the URL to {@code onNewWindow}.
   */
  @SuppressWarnings("unused")
  public int onNewWindowRequested(MemorySegment self, MemorySegment sender, MemorySegment args) {
    try {
      // ICoreWebView2NewWindowRequestedEventArgs: vtable[3] get_Uri, vtable[6] put_Handled
      final var url = argsUri(args);
      final var putHandled =
          Linker.nativeLinker()
              .downcallHandle(
                  Win32.vtableFn(args, 6), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
      final var _ = (int) putHandled.invokeExact(args, 1);
      fireNewWindowRequested(url);
    } catch (final Throwable t) {
      log.log(ERROR, "NewWindowRequested handler failed", t);
    }
    return 0;
  }

  /** Reads {@code get_Uri}, vtable index 3 on both navigation event argument interfaces. */
  private static String argsUri(MemorySegment args) throws Throwable {
    try (var a = Arena.ofConfined()) {
      final var pUri = a.allocate(ADDRESS);
      final var getUri =
          Linker.nativeLinker()
              .downcallHandle(
                  Win32.vtableFn(args, 3), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
      final var hr = (int) getUri.invokeExact(args, pUri);
      return Win32.takeComString(hr, pUri.get(ADDRESS, 0));
    }
  }

  /** Opens {@code uri} with its registered application through {@code ShellExecuteW}. */
  public static void openExternal(String uri) {
    Win32.shellOpen(uri);
  }

  private void revealWindow() {
    try {
      final var _ = (int) Win32.ShowWindow.invokeExact(hwnd, Win32.SW_SHOW);
      final var _ = (int) Win32.UpdateWindow.invokeExact(hwnd);
      final var _ = (MemorySegment) Win32.SetFocus.invokeExact(hwnd);
    } catch (final Throwable _) {
    }
    focusWebView2();
  }

  /** Converts physical pixels at the window's current DPI into logical (96 DPI) pixels. */
  private int toLogical(int physical) {
    return physical * Win32.DEFAULT_DPI / windowDpi();
  }

  private int windowDpi() {
    try {
      final var dpi = (int) Win32.GetDpiForWindow.invokeExact(hwnd);
      return dpi > 0 ? dpi : Win32.DEFAULT_DPI;
    } catch (final Throwable t) {
      return Win32.DEFAULT_DPI;
    }
  }

  /// WebMessage handler (JS -> Java)
  private void addWebMessageHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onWebMessage",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(this);
      webView2.addWebMessageReceived(
          buildComObject(
              Linker.nativeLinker()
                  .upcallStub(
                      mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("unused")
  public int onWebMessage(MemorySegment self, MemorySegment sender, MemorySegment args) {
    // vtable[5] is ICoreWebView2WebMessageReceivedEventArgs::TryGetWebMessageAsString
    try (var a = Arena.ofConfined()) {
      final var pStr = a.allocate(ADDRESS);
      final var tryGet =
          Linker.nativeLinker()
              .downcallHandle(
                  Win32.vtableFn(args, 5), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
      final var hr = (int) tryGet.invokeExact(args, pStr);
      if (hr == 0) {
        final var strPtr = pStr.get(ADDRESS, 0);
        if (strPtr.address() != 0) {
          final var json = strPtr.reinterpret(65536).getString(0, StandardCharsets.UTF_16LE);
          Win32.coTaskMemFree(strPtr);
          onMessage(json);
        }
      }
    } catch (final Throwable ignored) {
    }
    return 0;
  }

  private void addPermissionHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onPermissionRequested",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(this);
      webView2.addPermissionRequested(
          buildComObject(
              Linker.nativeLinker()
                  .upcallStub(
                      mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("unused")
  public int onPermissionRequested(MemorySegment self, MemorySegment sender, MemorySegment args) {
    try (var a = Arena.ofConfined()) {
      final var pKind = a.allocate(JAVA_INT);
      final var getKind =
          Linker.nativeLinker()
              .downcallHandle(
                  Win32.vtableFn(args, 4), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
      final var _ = (int) getKind.invokeExact(args, pKind);
      if (pKind.get(JAVA_INT, 0) == Win32.COREWEBVIEW2_PERMISSION_KIND_CLIPBOARD_READ) {
        final var putState =
            Linker.nativeLinker()
                .downcallHandle(
                    Win32.vtableFn(args, 7), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        putState.invokeExact(args, Win32.COREWEBVIEW2_PERMISSION_STATE_ALLOW);
      }
    } catch (final Throwable ignored) {
    }
    return 0;
  }

  private void addProcessFailedHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onProcessFailed",
                  MethodType.methodType(
                      int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class))
              .bindTo(this);
      webView2.addProcessFailed(
          buildComObject(
              Linker.nativeLinker()
                  .upcallStub(
                      mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS), arenaStubs)));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("unused")
  public int onProcessFailed(MemorySegment self, MemorySegment sender, MemorySegment args) {
    return 0;
  }

  private MemorySegment buildScriptAddedHandler() {
    try {
      final var mh =
          MethodHandles.lookup()
              .findVirtual(
                  Win32WebView.class,
                  "onScriptAdded",
                  MethodType.methodType(
                      int.class, MemorySegment.class, int.class, MemorySegment.class))
              .bindTo(this);
      return buildComObject(
          Linker.nativeLinker()
              .upcallStub(
                  mh, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS), arenaStubs));
    } catch (final ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("unused")
  public int onScriptAdded(MemorySegment self, int hr, MemorySegment idStr) {
    if (hr == 0 && idStr.address() != 0) {
      try {
        // idStr is an [in] LPCWSTR WebView2 owns, valid only for this callback.
        final var id = idStr.reinterpret(1024).getString(0, StandardCharsets.UTF_16LE);
        scriptIds.add(id);
      } catch (final Exception ignored) {
      }
    }
    // Unblocks the nativeAddUserScript that submitted this script, in submission order.
    final var cb = scriptDoneCallbacks.poll();
    if (cb != null) {
      cb.run();
    }
    return 0;
  }

  private void applySettings(boolean debug) {
    final var settings = webView2.getSettings();
    if (settings == null) {
      return;
    }
    settings.putIsStatusBarEnabled(false);
    settings.putAreDevToolsEnabled(debug);
  }

  private void applyTransparency() {
    controller.putDefaultBackgroundColor(0);
  }

  private void resizeWidget(MemorySegment hWnd) {
    if (hwndWidget == null || hwndWidget.address() == 0) {
      return;
    }
    try (var a = Arena.ofConfined()) {
      final var rect = Win32.getClientRect(hWnd, a);
      final var left = rect.get(JAVA_INT, 0);
      final var top = rect.get(JAVA_INT, 4);
      final var right = rect.get(JAVA_INT, 8);
      final var bottom = rect.get(JAVA_INT, 12);
      final var _ =
          (int) Win32.MoveWindow.invokeExact(hwndWidget, left, top, right - left, bottom - top, 1);
    } catch (final Throwable ignored) {
    }
  }

  private void resizeWebView2(MemorySegment hWnd) {
    if (controller == null) {
      return;
    }
    try (var a = Arena.ofConfined()) {
      final var rect = Win32.getClientRect(hWnd, a);
      final int l = rect.get(JAVA_INT, 0),
          t = rect.get(JAVA_INT, 4),
          r = rect.get(JAVA_INT, 8),
          b = rect.get(JAVA_INT, 12);
      if (r - l <= 0 || b - t <= 0) {
        return;
      }
      controller.putBounds(rect);
    }
  }

  private void focusWebView2() {
    if (controller != null) {
      controller.moveFocus(Win32.COREWEBVIEW2_MOVE_FOCUS_PROGRAMMATIC);
    }
  }

  private void applyMinMaxInfo(long lParam) {
    final var mmi = MemorySegment.ofAddress(lParam).reinterpret(40);
    if (maxW > 0 && maxH > 0) {
      mmi.set(JAVA_INT, Win32.MINMAX_ptMaxSize_x, maxW);
      mmi.set(JAVA_INT, Win32.MINMAX_ptMaxSize_y, maxH);
      mmi.set(JAVA_INT, Win32.MINMAX_ptMaxTrack_x, maxW);
      mmi.set(JAVA_INT, Win32.MINMAX_ptMaxTrack_y, maxH);
    }
    if (minW > 0 && minH > 0) {
      mmi.set(JAVA_INT, Win32.MINMAX_ptMinTrack_x, minW);
      mmi.set(JAVA_INT, Win32.MINMAX_ptMinTrack_y, minH);
    }
  }

  private static boolean isDarkTheme() {
    final var val =
        Win32.regQueryDword(
            Win32.HKEY_CURRENT_USER,
            "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
            "AppsUseLightTheme");
    return val == 0;
  }

  /// Message loop
  private void pumpLoop(BooleanSupplier done) {
    try (var a = Arena.ofConfined()) {
      final var msg = a.allocate(Win32.MSG_LAYOUT);
      for (; ; ) {
        if (done.getAsBoolean()) {
          break;
        }
        final var r = (int) Win32.GetMessageW.invokeExact(msg, MemorySegment.NULL, 0, 0);
        if (r <= 0 || msg.get(JAVA_INT, 8) == Win32.WM_QUIT) {
          break;
        }
        final var _ = (int) Win32.TranslateMessage.invokeExact(msg);
        final var _ = (long) Win32.DispatchMessageW.invokeExact(msg);
        if (done.getAsBoolean()) {
          break;
        }
      }
    } catch (final Throwable t) {
      throw new RuntimeException(t);
    }
  }

  /**
   * Builds a minimal COM object in {@link #arenaStubs} over a 4-slot vtable: {@code
   * QueryInterface}, {@code AddRef}, {@code Release}, then the given {@code Invoke} stub.
   *
   * <p>That covers {@code IUnknown} plus any of the single-method handler interfaces WebView2 calls
   * into, such as {@code ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler}.
   */
  private MemorySegment buildComObject(MemorySegment invokeStub) {
    final var vtable = arenaStubs.allocate(ADDRESS, 4);
    vtable.setAtIndex(ADDRESS, 0, qiStub());
    vtable.setAtIndex(ADDRESS, 1, addRefStub());
    vtable.setAtIndex(ADDRESS, 2, releaseStub());
    vtable.setAtIndex(ADDRESS, 3, invokeStub);
    final var obj = arenaStubs.allocate(ADDRESS);
    obj.set(ADDRESS, 0, vtable);
    return obj;
  }

  private MemorySegment qiStub() {
    if (cachedQI == null) {
      try {
        cachedQI =
            Linker.nativeLinker()
                .upcallStub(
                    MethodHandles.lookup()
                        .findVirtual(
                            Win32WebView.class,
                            "comQI",
                            MethodType.methodType(
                                int.class,
                                MemorySegment.class,
                                MemorySegment.class,
                                MemorySegment.class))
                        .bindTo(this),
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS),
                    arenaStubs);
      } catch (final ReflectiveOperationException e) {
        throw new RuntimeException(e);
      }
    }
    return cachedQI;
  }

  private MemorySegment addRefStub() {
    if (cachedAddRef == null) {
      try {
        cachedAddRef =
            Linker.nativeLinker()
                .upcallStub(
                    MethodHandles.lookup()
                        .findVirtual(
                            Win32WebView.class,
                            "comAddRef",
                            MethodType.methodType(long.class, MemorySegment.class))
                        .bindTo(this),
                    FunctionDescriptor.of(JAVA_LONG, ADDRESS),
                    arenaStubs);
      } catch (final ReflectiveOperationException e) {
        throw new RuntimeException(e);
      }
    }
    return cachedAddRef;
  }

  private MemorySegment releaseStub() {
    if (cachedRelease == null) {
      try {
        cachedRelease =
            Linker.nativeLinker()
                .upcallStub(
                    MethodHandles.lookup()
                        .findVirtual(
                            Win32WebView.class,
                            "comRelease",
                            MethodType.methodType(long.class, MemorySegment.class))
                        .bindTo(this),
                    FunctionDescriptor.of(JAVA_LONG, ADDRESS),
                    arenaStubs);
      } catch (final ReflectiveOperationException e) {
        throw new RuntimeException(e);
      }
    }
    return cachedRelease;
  }

  /**
   * {@code IUnknown::QueryInterface}, returning the object itself whatever is asked for. WebView2
   * only ever queries interfaces this handler is meant to implement.
   */
  @SuppressWarnings("unused")
  private int comQI(MemorySegment self, MemorySegment iid, MemorySegment ppv) {
    if (ppv.address() != 0) {
      handlerRefs.incrementAndGet();
      ppv.reinterpret(ADDRESS.byteSize()).set(ADDRESS, 0, self);
    }
    return 0; // S_OK
  }

  /** {@code IUnknown::AddRef}, counted for the whole window in {@link #handlerRefs}. */
  @SuppressWarnings("unused")
  private long comAddRef(MemorySegment self) {
    return handlerRefs.incrementAndGet();
  }

  /** {@code IUnknown::Release}. Nothing is freed here, see {@link #freeRetired}. */
  @SuppressWarnings("unused")
  private long comRelease(MemorySegment self) {
    return handlerRefs.decrementAndGet();
  }

  /// Calls IUnknown::AddRef on a native COM object to keep it alive past the current callback.
  private static void nativeAddRef(MemorySegment comObj) {
    try {
      final var addRef =
          Linker.nativeLinker()
              .downcallHandle(
                  Win32.vtableFn(comObj, 1), // IUnknown::AddRef
                  FunctionDescriptor.of(JAVA_INT, ADDRESS));
      final var _ = (int) addRef.invokeExact(comObj);
    } catch (final Throwable ignored) {
    }
  }
}

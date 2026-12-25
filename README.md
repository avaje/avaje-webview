![Supported JVM Versions](https://img.shields.io/badge/JVM-25+-brightgreen.svg?&logo=openjdk)
[![Discord](https://img.shields.io/discord/1074074312421683250?color=%237289da&label=discord)](https://discord.gg/Qcqf9R27BR)
[![Build](https://github.com/avaje/avaje-webview/actions/workflows/build.yml/badge.svg)](https://github.com/avaje/avaje-webview/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-MIT-blue)](https://github.com/avaje/avaje-webview/blob/main/LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/io.avaje.webview/avaje-webview.svg?label=Maven%20Central)](https://mvnrepository.com/artifact/io.avaje.webview/avaje-webview)
[![javadoc](https://javadoc.io/badge2/io.avaje.webview/avaje-webview/javadoc.svg?color=purple)](https://javadoc.io/doc/io.avaje.webview/avaje-webview)

## [Avaje Webview](https://avaje.io/webview/)

Avaje Webview wraps native platform webview engines to provide a clean interface for building modern cross-platform GUIs.

Uses **Java 25 FFM** (Foreign Function & Memory) to call native libraries directly.

This is an enhanced fork of https://github.com/webview/webview_java with some [major differences](#notable-changes-from-upstream)

## Platform requirements

| Platform | Engine | Requirement |
|----------|--------|-------------|
| **Linux** | WebKitGTK 6.0 | `libgtk-4`, `libwebkitgtk-6.0`, `libjavascriptcoregtk-6.0` must be installed |
| **macOS** | WKWebView | Built into macOS |
| **Windows** | WebView2 (Edge) | Microsoft Edge or the WebView2 Runtime must be installed (Edge is pre-installed on Windows 10+) |

Linux install example (Debian/Ubuntu):
```sh
sudo apt-get install libgtk-4-1 libwebkitgtk-6.0-4 libjavascriptcoregtk-6.0-1
```

## How to use

#### Add dependency

```xml
<dependency>
    <groupId>io.avaje.webview</groupId>
    <artifactId>avaje-webview</artifactId>
    <version>${version}</version>
</dependency>
```
#### JVM flags

On **macOS**, the first webview must be created on the OS main thread. Pass `-XstartOnFirstThread` to the JVM:

```sh
java -XstartOnFirstThread --enable-native-access=ALL-UNNAMED -jar myapp.jar
```

#### Build a Webview

```java
Webview webview = Webview.builder()
    .enableDeveloperTools(true)
    .title("My App")
    .html("<h1>Hello World</h1>")
    .build();

webview.run();
```

Or navigate to a URL:

```java
Webview webview = Webview.builder()
    .title("My App")
    .navigate("https://avaje.io")
    .build();

webview.run();
```

## Options

### Window Properties

```java
Webview webview = Webview.builder()
    .title("Configurable Window")
    .width(1200)
    .height(800)
    .enableDeveloperTools(true) // Enable right-click > Inspect
    .resizable(false)           // Lock to width/height, skips the next option and min/maxSize
    .maximizable(false)         // Hide/disable the maximize button (ignored on Linux)
    .maximize(true)             // Start maximized (ignored if fullscreen(true))
    .fullscreen(true)           // Start fullscreen, takes precedence over maximize
    .minSize(600, 400)          // Minimum size the user can resize to
    .maxSize(1920, 1080)        // Maximum size the user can resize to (ignored on Linux)
    .build();

// Set window constraints after creation
webview.setMinSize(600, 400);
webview.setMaxSize(1920, 1080); // Ignored on Linux

// Or lock to a fixed size
webview.setFixedSize(800, 600);

// Maximize or fullscreen
webview.maximizeWindow();
webview.fullscreen();

// Dark mode
webview.setDarkAppearance(true);
```

### Borderless Windows

```java
Webview webview = Webview.builder()
    .borderless(true) // No title bar, borders, or minimize/maximize/close buttons
    .build();
```

Combine with `webview.startWindowDrag()` to implement a custom draggable title bar, since a
borderless window has no native title bar for the user to grab.

Keep the native outline (drop shadow and thin border) while still removing the title bar:

```java
Webview webview = Webview.builder()
    .borderless(true, true) // outline=true keeps the native border/shadow
    .build();
```

- **Windows**: only the title bar area is removed; left/right/bottom borders and the DWM shadow remain.
- **macOS**: uses a transparent, hidden title bar so the window shadow/border are retained.
- **Linux**: the title bar is replaced with an empty one, so the window stays decorated and keeps its GTK border and shadow.

### Transparent Windows

```java
Webview webview = Webview.builder()
    .borderless(true)
    .transparent(true) // Window background is see-through wherever the page doesn't paint
    .html("<body style='background:transparent'>...</body>")
    .build();
```

Combine with a page that only paints part of its area (e.g. `background: transparent` plus a
`backdrop-filter: blur(...)` card) to get a native-looking translucent window. Usually paired with
`borderless(true)` so there's no opaque title bar left behind.

### Child Windows

```java
Webview parent = Webview.builder().title("Parent").build();

Webview child = Webview.builder()
    .title("Child")
    .parent(parent) // Blocks the parent's input until this window closes
    .build();
```

The parent window is disabled (blocked from mouse/keyboard input) as soon as the child is built,
and re-enabled automatically when the child closes.

Pass `true` as a second argument to `parent(...)` to keep the parent locked to the child's
position while dragging (Windows and macOS only currently):

```java
Webview child = Webview.builder()
    .parent(parent, true) // parent moves with the child when dragged
    .build();
```

### Set Window Icon

```java
// From file path
webview.setIcon(Path.of("icon.ico"));

// From classpath resource
webview.setIcon(getClass().getResource("/icon.ico").toURI());
```

> **Note:** GTK4 dropped support for arbitrary file-based window icons. On Linux, the app icon
> is set via the `.desktop` file and icon theme. `setIcon` is a no-op on Linux.

### Window Events

```java
webview.onResize(size -> System.out.println("now " + size.width() + "x" + size.height()));
webview.onFocusChanged(focused -> System.out.println(focused ? "focused" : "unfocused"));
webview.onPageLoaded(url -> System.out.println("loaded " + url));
```

`onCloseRequested` lets you stop the user from closing the window, for example to ask about unsaved changes first. Calling `close()` yourself always
works, so you can close for real once they confirm:

```java
webview.onCloseRequested(() -> {
  if (!hasUnsavedChanges()) {
    return true;
  }
  webview.eval("askToClose()"); // the page asks, then calls a binding that runs webview.close()
  return false;
});
```

`onNavigate` runs before the page goes somewhere else (a link click, a script changing `location`, redirects, etc.). Return `false` to stay put. A common use is keeping your app's own pages in the window and sending everything else to the browser:

```java
webview.onNavigate(url -> {
  if (url.startsWith("https://myapp.example/")) {
    return true;
  }
  Webview.openExternal(URI.create(url));
  return false;
});
```

Iframes are checked too. Navigations started in Java with `navigate` or `setHTML` are not.

```java
webview.onNewWindow(url -> System.out.println("page wanted a window for " + url));
```

### Serving App Assets

`html(...)` leaves the page on `about:blank`, where ES modules, `fetch` and `localStorage` don't behave as they do on a real site. `assets` serves your bundled frontend from its own origin instead, with no local HTTP server or open port:

```java
Webview.builder()
    .assets("app", AssetHandler.classpath("/web")) // or AssetHandler.directory(Path.of("dist"))
    .navigate("app://localhost/index.html")
    .build()
    .run();
```

A handler is any function from `AssetRequest` to `AssetResponse`, so it can also answer from code:

```java
final var files = AssetHandler.classpath("/web");
builder.assets("app", request -> request.path().equals("/api/time")
    ? AssetResponse.ok(LocalTime.now().toString(), "text/plain")
    : files.handle(request));
```

Handlers run on the UI thread, so keep them quick. Pages are served from `<scheme>://localhost` on every platform, so the scheme `app` gives URLs like `app://localhost/index.html`.

### Separate Browser Data

By default every app built on this library shares one store for `localStorage`, IndexedDB, cookies and the cache. Give yours its own:

```java
builder.dataDirectory(Path.of(System.getProperty("user.home"), ".my-app", "webview"));
```

Windows and Linux keep the data in that directory. macOS 14 and later keep a separate store that WebKit places under `~/Library/WebKit`, named after the directory; older macOS versions fall back to the shared store.

> **Note:** On Windows, WebView2 won't open a data directory that another running window uses with a different set of asset schemes. Webviews that register different schemes need their own data directories. Without `dataDirectory`, the default one already gets a suffix per set of schemes.

## Java-JavaScript Bridge

### Executing JavaScript from Java

```java
Webview webview = Webview.builder()
    .html("<html><body><h1 id='title'>Original</h1></body></html>")
    .build();

// Execute JavaScript in the webview once the page has loaded
webview.onPageLoaded(_ -> webview.eval("document.getElementById('title').textContent = 'Updated!';"));

webview.run();
```

### Reading values back from JavaScript

`eval` doesn't give you anything back. When you need a value from the page, use `evalResult`,
which returns the result as JSON:

```java
webview.evalResult("document.getElementById('name').value")
    .thenAccept(json -> System.out.println(json)); // "\"Ada\""

// await works too, and returned Promises are waited on
webview.evalResult("await fetch('/status').then(r => r.json())")
    .thenAccept(json -> System.out.println(json));
```

The future completes on the UI thread. From a background thread you can block on it with
`get()` or `join()`. On the UI thread, such as inside a binding, blocking would freeze the
window forever, so those calls throw `IllegalStateException`. Use `thenAccept` and
friends there.

### Calling Java from JavaScript

Bind Java functions as async `window` globals that return Promises:

```java
Webview webview = Webview.builder()
    .title("Java Bridge Example")
    .html("""
        <!DOCTYPE html>
        <html>
        <body>
           <button onclick="callJava()">Call Java</button>
           <div id="result"></div>
           <script>
               async function callJava() {
                   try {
                       const result = await greet('World');
                       document.getElementById('result').textContent = result;
                   } catch (error) {
                       console.error('Java error:', error);
                   }
               }
           </script>
        </body>
        </html>
    """)
    .build();

// Bind Java method to JavaScript, args arrive as a JSON array string
webview.bind("greet", (String jsonArgs) -> {
    return "\"Hello, " + jsonArgs + "!\""; // return value must be valid JSON
});

webview.run();
```

Binding callbacks receive arguments as a JSON array string and must return a valid JSON string.
The JavaScript side receives the return value as the resolved Promise value. These examples use
[avaje-jsonb](https://github.com/avaje/avaje-jsonb), but any JSON library works.

### Complex Data Exchange

```java
@Json
record User(String name, int age) {}

@Json
record UserRequest(String action, String userId) {}

Webview webview = Webview.builder()
    .html("""
        <script>
            async function getUser() {
                const user = await fetchUser({ action: 'get', userId: '123' });
                console.log(user.name, user.age);
            }
        </script>
    """)
    .build();

webview.bind("fetchUser", (String jsonArgs) -> {
    UserRequest request = Jsonb.instance().type(UserRequest.class).list().fromJson(jsonArgs).getFirst();
    User user = new User("Alice", 30);
    return Jsonb.instance().toJson(user);
});

webview.onPageLoaded(_ -> webview.eval("getUser();"));
webview.run();
```

## Multiple Windows

Multiple windows are supported on all platforms. Additional windows can be created from any
thread once the first window's event loop is running.

```java
try (var w1 = Webview.builder().build()) {
    w1.bind("openSecond", _ -> {
        Thread.ofPlatform().start(() -> {
            try (var w2 = Webview.builder().html("<h1>Window 2</h1>").build()) {
                w2.run();
            }
        });
        return "null";
    });
    w1.setHTML("<button onclick='openSecond()'>Open second window</button>");
    w1.run();
}
```

**macOS constraint:** the first `Webview` must be created on the OS main thread
(`-XstartOnFirstThread`). Additional windows may be created from background threads.

**Linux constraint:** the first `Webview` must be created on the thread that will call `run()`.
All subsequent windows dispatch their init to that thread automatically.

## Console output

```java
Webview webview = Webview.builder()
    .redirectConsole(true) // Defaults to false
    .build();
```

With `redirectConsole(true)`, `console.log`, `console.warn`, `console.error`, etc. are forwarded
to `java.lang.System.Logger` under the name `io.avaje.webview`. Configure your logging
framework to see webview JS console output.

## Notable changes from upstream

- Use **FFM** instead of JNA, no embedded native libraries
- Full **JPMS** support
- Pure **Java 25** implementation
- Support for **GraalVM native image**
- Builder pattern replaces constructors
- **Multi-window** support on macOS and Linux
- Extended window API: `setIcon`, `maximizeWindow`, `fullscreen`, `setDarkAppearance`, `setFixedSize`, `setMinSize`, `setMaxSize`
- Optional **console redirection** (JS console -> Java logger)
- Remove dependency on `co.casterlabs.commons:platform`
- Remove dependency on `co.casterlabs.commons:io`
- Remove Lombok and Jetbrains annotations; replaced with JSpecify (`@NonNull`, `@Nullable`)

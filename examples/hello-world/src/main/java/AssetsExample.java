import io.avaje.webview.Webview;
import io.avaje.webview.assets.AssetHandler;
import io.avaje.webview.assets.AssetResponse;

/// Loads a bundled frontend from src/main/resources/web over the "app" scheme, with no HTTP
/// server, so ES modules, fetch() and localStorage work as they do on a real site.
///
/// Browser data goes in its own directory, so the visit counter survives restarts and isn't
/// shared with other apps. Run it twice to see the count go up.
void main() {
  final var files = AssetHandler.classpath("/web");
  // A handler can also answer from code: anything under /api is made on the spot.
  final AssetHandler handler =
      request -> {
        if (request.path().equals("/api/time")) {
          return AssetResponse.ok(LocalTime.now().toString(), "text/plain");
        }
        return files.handle(request);
      };

  final var webview =
      Webview.builder()
          .title("Assets")
          .width(640)
          .height(480)
          .assets("app", handler)
          .dataDirectory(Path.of(System.getProperty("user.home"), ".avaje-webview-assets-example"))
          .navigate(Webview.assetUrl("app", "/index.html"))
          .build();

  // needs JVM argument -XstartOnFirstThread on macOS
  webview.run();
}

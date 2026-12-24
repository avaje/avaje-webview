package io.avaje.webview.assets;

import module java.base;

import module org.jspecify;

final class DResourceLoader implements ClassResourceLoader {

  private final Class<?> clazz;

  DResourceLoader(Class<?> clazz) {
    this.clazz = Objects.requireNonNull(clazz);
  }

  @Override
  public @Nullable URL loadResource(String resourcePath) {
    final var name = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
    // Class.getResource needs a leading `/` to search from the root rather than the package
    final var url = clazz.getResource("/" + name);
    if (url != null) {
      return url;
    }
    // search the module path for top level resource
    final var system = ClassLoader.getSystemResource(name);
    if (system != null) {
      return system;
    }
    final var context = Thread.currentThread().getContextClassLoader();
    return context == null ? null : context.getResource(name);
  }
}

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
    // cp resources always have to have a leading `/`
    final var path = Objects.requireNonNull(resourcePath).transform(this::prependSlash);
    final var url = clazz.getResource(path);
    if (url != null) {
      return url;
    }
    // search the module path for top level resource
    final var name = path.substring(1);
    final var system = ClassLoader.getSystemResource(name);
    if (system != null) {
      return system;
    }
    final var context = Thread.currentThread().getContextClassLoader();
    return context == null ? null : context.getResource(name);
  }

  private String prependSlash(String s) {
    return !s.isEmpty() && s.charAt(0) == '/' ? s : "/" + s;
  }
}

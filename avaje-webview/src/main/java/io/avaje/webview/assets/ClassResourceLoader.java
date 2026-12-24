package io.avaje.webview.assets;

import module java.base;

import module org.jspecify;

/**
 * Resource loader that works on the classpath or module path.
 *
 * <p>{@link #fromClass(Class)} looks resources up through a class, which on the module path finds
 * them in that class's own module, packages it doesn't open included. As a fallback, the system
 * class loader and then the thread context class loader are searched.
 *
 * @see AssetHandler#classpath(ClassResourceLoader, String)
 */
@FunctionalInterface
public interface ClassResourceLoader {

  /**
   * Create a {@code ClassResourceLoader} instance based on a given Class.
   *
   * @param clazz The class to use for resource loading, usually one in the module that holds the
   *     resources.
   * @return A new {@code ClassResourceLoader} instance.
   */
  static ClassResourceLoader fromClass(Class<?> clazz) {
    return new DResourceLoader(clazz);
  }

  /**
   * Loads the specified resource and returns its URL.
   *
   * @param resourcePath The path to the resource, such as {@code "/web/index.html"}.
   * @return The URL of the resource, or {@code null} if there is none.
   */
  @Nullable URL loadResource(String resourcePath);
}

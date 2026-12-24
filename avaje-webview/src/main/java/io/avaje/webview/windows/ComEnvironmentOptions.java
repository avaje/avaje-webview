package io.avaje.webview.windows;

import static java.lang.System.Logger.Level.ERROR;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import module java.base;

/**
 * An {@code ICoreWebView2EnvironmentOptions} that registers custom URI schemes.
 *
 * <p>The object lives in native memory, laid out so its callbacks need nothing but {@code self}:
 *
 * <pre>
 *  0  vtable of ICoreWebView2EnvironmentOptions
 *  8  vtable of ICoreWebView2EnvironmentOptions4
 * 16  number of registrations
 * 24  ICoreWebView2CustomSchemeRegistration*, one per scheme
 * </pre>
 *
 * A registration is its vtable followed by a pointer to the scheme name. Everything is allocated
 * once per set of schemes and never freed, as WebView2 doesn't say when it lets go of the options.
 */
@SuppressWarnings("unused")
final class ComEnvironmentOptions {

  private static final System.Logger log = System.getLogger("io.avaje.webview");

  private static final int E_NOTIMPL = 0x80004001;
  private static final int E_NOINTERFACE = 0x80004002;
  private static final int E_OUTOFMEMORY = 0x8007000E;

  /** The first stable runtime with {@code ICoreWebView2EnvironmentOptions4}. */
  private static final String TARGET_VERSION = "110.0.1587.40";

  private static final long PTR = ADDRESS.byteSize();
  private static final long COUNT_OFFSET = 2 * PTR;
  private static final long REGISTRATIONS_OFFSET = 3 * PTR;

  private static final Arena ARENA = Arena.global();

  private static final MemorySegment IID_UNKNOWN =
      Win32.guid(ARENA, "00000000-0000-0000-c000-000000000046");
  private static final MemorySegment IID_OPTIONS =
      Win32.guid(ARENA, "2fde08a8-1e9a-4766-8c05-95a9ceb9d1c5");
  private static final MemorySegment IID_OPTIONS4 =
      Win32.guid(ARENA, "ac52d13f-0d38-475a-9dca-876580d6793e");
  private static final MemorySegment IID_REGISTRATION =
      Win32.guid(ARENA, "d60ac92c-37a6-4b26-a39e-95cfe59047bb");

  private static final MemorySegment OPTIONS_VTABLE;
  private static final MemorySegment OPTIONS4_VTABLE;
  private static final MemorySegment REGISTRATION_VTABLE;

  private static final Map<Set<String>, MemorySegment> CACHE = new ConcurrentHashMap<>();

  static {
    try {
      final var lookup = MethodHandles.lookup();
      final var refType = MethodType.methodType(long.class, MemorySegment.class);
      final var twoArgs =
          MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class);
      final var threeArgs = twoArgs.appendParameterTypes(MemorySegment.class);
      final var self = ComEnvironmentOptions.class;

      final var ref = stub(lookup.findStatic(self, "refCount", refType));
      final var notImplemented = stub(lookup.findStatic(self, "notImplemented", twoArgs));
      final var getNull = stub(lookup.findStatic(self, "getNull", twoArgs));
      final var getFalse = stub(lookup.findStatic(self, "getFalse", twoArgs));
      final var getTrue = stub(lookup.findStatic(self, "getTrue", twoArgs));

      OPTIONS_VTABLE =
          vtable(
              stub(lookup.findStatic(self, "queryOptions", threeArgs)),
              ref,
              ref,
              getNull, // get_AdditionalBrowserArguments
              notImplemented,
              getNull, // get_Language
              notImplemented,
              stub(lookup.findStatic(self, "getTargetVersion", twoArgs)),
              notImplemented,
              getFalse, // get_AllowSingleSignOnUsingOSPrimaryAccount
              notImplemented);
      OPTIONS4_VTABLE =
          vtable(
              stub(lookup.findStatic(self, "queryOptions4", threeArgs)),
              ref,
              ref,
              stub(lookup.findStatic(self, "getRegistrations", threeArgs)),
              notImplemented);
      REGISTRATION_VTABLE =
          vtable(
              stub(lookup.findStatic(self, "queryRegistration", threeArgs)),
              ref,
              ref,
              stub(lookup.findStatic(self, "getSchemeName", twoArgs)),
              getTrue, // get_TreatAsSecure
              notImplemented,
              stub(lookup.findStatic(self, "getAllowedOrigins", threeArgs)),
              notImplemented,
              getTrue, // get_HasAuthorityComponent
              notImplemented);
    } catch (final ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private ComEnvironmentOptions() {}

  static MemorySegment forSchemes(Set<String> schemes) {
    return CACHE.computeIfAbsent(Set.copyOf(schemes), ComEnvironmentOptions::create);
  }

  private static MemorySegment create(Set<String> schemes) {
    final var options = ARENA.allocate(REGISTRATIONS_OFFSET + schemes.size() * PTR, PTR);
    options.set(ADDRESS, 0, OPTIONS_VTABLE);
    options.set(ADDRESS, PTR, OPTIONS4_VTABLE);
    options.set(JAVA_LONG, COUNT_OFFSET, schemes.size());
    var offset = REGISTRATIONS_OFFSET;
    // Sorted, as WebView2 wants identical registrations from everyone sharing a data directory.
    for (final var scheme : new TreeSet<>(schemes)) {
      final var registration = ARENA.allocate(ADDRESS, 2);
      registration.set(ADDRESS, 0, REGISTRATION_VTABLE);
      registration.set(ADDRESS, PTR, ARENA.allocateFrom(scheme, StandardCharsets.UTF_16LE));
      options.set(ADDRESS, offset, registration);
      offset += PTR;
    }
    return options;
  }

  private static MemorySegment stub(MethodHandle method) {
    final var type = method.type();
    final var args = new MemoryLayout[type.parameterCount()];
    Arrays.fill(args, ADDRESS);
    final var descriptor =
        FunctionDescriptor.of(type.returnType() == long.class ? JAVA_LONG : JAVA_INT, args);
    return Linker.nativeLinker().upcallStub(method, descriptor, ARENA);
  }

  private static MemorySegment vtable(MemorySegment... functions) {
    final var table = ARENA.allocate(ADDRESS, functions.length);
    for (var i = 0; i < functions.length; i++) {
      table.setAtIndex(ADDRESS, i, functions[i]);
    }
    return table;
  }

  // The callbacks below are IUnknown and property methods

  private static long refCount(MemorySegment self) {
    return 1;
  }

  /** Stands in for every setter. Any arguments after the second are ignored. */
  private static int notImplemented(MemorySegment self, MemorySegment value) {
    return E_NOTIMPL;
  }

  private static int queryOptions(MemorySegment self, MemorySegment iid, MemorySegment out) {
    return queryOptionsAt(self.address(), iid, out);
  }

  private static int queryOptions4(MemorySegment self, MemorySegment iid, MemorySegment out) {
    return queryOptionsAt(self.address() - PTR, iid, out);
  }

  private static int queryOptionsAt(long options, MemorySegment iid, MemorySegment out) {
    if (matches(iid, IID_UNKNOWN) || matches(iid, IID_OPTIONS)) {
      return putPointer(out, MemorySegment.ofAddress(options));
    }
    if (matches(iid, IID_OPTIONS4)) {
      return putPointer(out, MemorySegment.ofAddress(options + PTR));
    }
    putPointer(out, MemorySegment.NULL);
    return E_NOINTERFACE;
  }

  private static int queryRegistration(MemorySegment self, MemorySegment iid, MemorySegment out) {
    if (matches(iid, IID_UNKNOWN) || matches(iid, IID_REGISTRATION)) {
      return putPointer(out, self);
    }
    putPointer(out, MemorySegment.NULL);
    return E_NOINTERFACE;
  }

  private static int getNull(MemorySegment self, MemorySegment out) {
    return putPointer(out, MemorySegment.NULL);
  }

  private static int getFalse(MemorySegment self, MemorySegment out) {
    return putInt(out, 0);
  }

  private static int getTrue(MemorySegment self, MemorySegment out) {
    return putInt(out, 1);
  }

  private static int getTargetVersion(MemorySegment self, MemorySegment out) {
    return putString(out, TARGET_VERSION);
  }

  private static int getSchemeName(MemorySegment self, MemorySegment out) {
    final var name = self.reinterpret(2 * PTR).get(ADDRESS, PTR);
    return putString(out, name.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_16LE));
  }

  /** {@code self} is the Options4 pointer, one vtable into the object. */
  private static int getRegistrations(MemorySegment self, MemorySegment count, MemorySegment out) {
    final var options = MemorySegment.ofAddress(self.address() - PTR);
    final var size = options.reinterpret(REGISTRATIONS_OFFSET).get(JAVA_LONG, COUNT_OFFSET);
    final var array = allocate(size * PTR);
    if (array.address() == 0) {
      return E_OUTOFMEMORY;
    }
    MemorySegment.copy(
        options.reinterpret(REGISTRATIONS_OFFSET + size * PTR),
        REGISTRATIONS_OFFSET,
        array,
        0,
        size * PTR);
    putInt(count, (int) size);
    return putPointer(out, array);
  }

  /** Lets any origin ask. The page still needs CORS headers to read the answer. */
  private static int getAllowedOrigins(MemorySegment self, MemorySegment count, MemorySegment out) {
    final var array = allocate(PTR);
    if (array.address() == 0) {
      return E_OUTOFMEMORY;
    }
    final var hr = putString(array, "*");
    if (hr != 0) {
      Win32.coTaskMemFree(array);
      return hr;
    }
    putInt(count, 1);
    return putPointer(out, array);
  }

  private static boolean matches(MemorySegment iid, MemorySegment expected) {
    return iid.reinterpret(16).mismatch(expected) == -1;
  }

  private static int putPointer(MemorySegment out, MemorySegment value) {
    out.reinterpret(PTR).set(ADDRESS, 0, value);
    return 0;
  }

  private static int putInt(MemorySegment out, int value) {
    out.reinterpret(JAVA_INT.byteSize()).set(JAVA_INT, 0, value);
    return 0;
  }

  /** Hands out a copy of {@code value}, which WebView2 frees with {@code CoTaskMemFree}. */
  private static int putString(MemorySegment out, String value) {
    final var chars = (value + "\0").getBytes(StandardCharsets.UTF_16LE);
    final var copy = allocate(chars.length);
    if (copy.address() == 0) {
      return E_OUTOFMEMORY;
    }
    MemorySegment.copy(chars, 0, copy, JAVA_BYTE, 0, chars.length);
    return putPointer(out, copy);
  }

  private static MemorySegment allocate(long size) {
    try {
      final var memory = (MemorySegment) Win32.CoTaskMemAlloc.invokeExact(size);
      return memory.address() == 0 ? memory : memory.reinterpret(size);
    } catch (final Throwable t) {
      log.log(ERROR, "CoTaskMemAlloc failed", t);
      return MemorySegment.NULL;
    }
  }
}

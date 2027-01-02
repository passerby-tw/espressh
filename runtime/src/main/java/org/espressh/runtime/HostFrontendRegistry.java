package org.espressh.runtime;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.runtime.frontend.AwtermFrontendProvider;
import org.espressh.runtime.frontend.FrontendHost;
import org.espressh.runtime.frontend.XtermFrontendProvider;

/**
 * Per-JVK Host infrastructure manager for optional terminal frontends ({@code awterm} sidecar and
 * {@code xterm} web frontend). Shared between boot-time {@code -Despressh.frontend} activation and
 * interactive {@code esh} built-in {@code awterm}/{@code xterm} commands so at most one AWTerm
 * sidecar JVM and one local xterm HTTP/WebSocket server exist per Core.
 */
final class HostFrontendRegistry implements AutoCloseable {
  private final FrontendHost host;
  private final Path hostJavaHome;
  private final Path bootstrap;
  private final PrintStream diagnostics;
  private final Path trustedBrowserPath;
  private final boolean interactiveConsole;

  private AwtermFrontendProvider awtermProvider;
  private XtermFrontendProvider xtermProvider;
  private boolean closed;

  HostFrontendRegistry(
      JVK kernel,
      Path hostJavaHome,
      Path bootstrap,
      LaunchRequest shellTemplate,
      PrintStream diagnostics,
      Path trustedBrowserPath,
      boolean interactiveConsole) {
    this.host = new JvkFrontendHost(kernel, shellTemplate);
    this.hostJavaHome = Objects.requireNonNull(hostJavaHome, "hostJavaHome");
    this.bootstrap = Objects.requireNonNull(bootstrap, "bootstrap");
    this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics");
    this.trustedBrowserPath = trustedBrowserPath;
    this.interactiveConsole = interactiveConsole;
  }

  synchronized String open(String rawId) {
    if (closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Frontend registry is closed");
    }
    String id = rawId == null ? "" : rawId.trim().toLowerCase(Locale.ROOT);
    try {
      if ("awterm".equals(id)) {
        AwtermFrontendProvider provider = awtermProvider();
        if (!provider.isAvailable()) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR,
              "FRONTEND_UNAVAILABLE: awterm: AWTerm distribution not found under "
                  + resolveAwtermDir(bootstrap)
                  + " (expected awterm.jar and api/jvk-api.jar)");
        }
        long sid = provider.openWindow("Espressh", 80, 24);
        return "awterm: opened window #" + sid;
      }
      if ("xterm".equals(id)) {
        XtermFrontendProvider provider = xtermProvider();
        if (!provider.isAvailable()) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR,
              "FRONTEND_UNAVAILABLE: xterm: Interactive Host Console is required for one-time pairing");
        }
        provider.openWindow("Espressh", 80, 24);
        return "xterm: " + provider.baseUrl();
      }
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Unsupported frontend provider: " + id);
    } catch (IOException failure) {
      throw new KernelException(
          ErrorCode.START_FAILED, "FRONTEND_UNAVAILABLE: " + id + ": " + failure.getMessage(), failure);
    }
  }

  synchronized boolean isAvailable(String rawId) {
    if (closed) return false;
    String id = rawId == null ? "" : rawId.trim().toLowerCase(Locale.ROOT);
    if ("awterm".equals(id)) return awtermProvider().isAvailable();
    if ("xterm".equals(id)) return xtermProvider().isAvailable();
    return false;
  }

  private AwtermFrontendProvider awtermProvider() {
    if (awtermProvider == null) {
      awtermProvider =
          new AwtermFrontendProvider(host, hostJavaHome, resolveAwtermDir(bootstrap), diagnostics);
    }
    return awtermProvider;
  }

  private XtermFrontendProvider xtermProvider() {
    if (xtermProvider == null) {
      xtermProvider =
          new XtermFrontendProvider(host, diagnostics, interactiveConsole, trustedBrowserPath);
    }
    return xtermProvider;
  }

  /**
   * Resolves the optional AWTerm sidecar directory:
   * 1. Explicit {@code -Despressh.frontend.awterm.dir} override if set.
   * 2. {@code <base>/share/awterm} (preferred Unix/TruffleShell-aligned layout).
   * 3. {@code <base>/AWTerm} (legacy fallback if {@code share/awterm/awterm.jar} is absent).
   */
  static Path resolveAwtermDir(Path bootstrap) {
    String override = System.getProperty("espressh.frontend.awterm.dir", "").trim();
    if (!override.isEmpty()) {
      return Path.of(override).toAbsolutePath().normalize();
    }
    Path base = bootstrap == null ? Path.of(".") : bootstrap.getParent();
    if (base == null) base = Path.of(".");
    Path shareDir = base.resolve("share").resolve("awterm").toAbsolutePath().normalize();
    if (Files.isRegularFile(shareDir.resolve("awterm.jar"))) {
      return shareDir;
    }
    Path legacyDir = base.resolve("AWTerm").toAbsolutePath().normalize();
    if (Files.isRegularFile(legacyDir.resolve("awterm.jar"))) {
      return legacyDir;
    }
    return shareDir;
  }

  @Override
  public synchronized void close() {
    closed = true;
    if (awtermProvider != null) {
      try {
        awtermProvider.close();
      } catch (RuntimeException ignored) {
      }
      awtermProvider = null;
    }
    if (xtermProvider != null) {
      try {
        xtermProvider.close();
      } catch (RuntimeException ignored) {
      }
      xtermProvider = null;
    }
  }
}

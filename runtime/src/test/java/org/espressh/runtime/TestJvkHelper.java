package org.espressh.runtime;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.espressh.core.LaunchRequest;
import org.espressh.core.VirtualTerminalService;
import org.espressh.runtime.frontend.FrontendHost;

/** Test-only helper exposing package-private JVK construction and JvkFrontendHost to subpackages. */
public final class TestJvkHelper {
  private TestJvkHelper() {}

  public static JVK startHostJvk(Path workDir, ByteArrayOutputStream consoleOut) throws Exception {
    Path javaHome = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap =
        Path.of(JVK.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    JVK kernel =
        new JVK(
            javaHome,
            bootstrap,
            new JVK.Frontend(
                true,
                new VirtualTerminalService.Size(80, 24),
                consoleOut,
                consoleOut,
                8192),
            64,
            true,
            null);
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            workDir,
            Map.of(),
            List.of(bootstrap));
    kernel.startInit(initReq);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (kernel.initialTerminal() == null && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    var initial = kernel.initialTerminal();
    if (initial == null) {
      kernel.close();
      throw new IllegalStateException("Initial terminal was not created by jbox:init");
    }
    initial.execution().readyCompletion().get(10, TimeUnit.SECONDS);
    return kernel;
  }

  public static FrontendHost frontendHost(JVK kernel, Path workDir) throws Exception {
    Path bootstrap =
        Path.of(JVK.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
    LaunchRequest shellTemplate =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:esh"),
            workDir,
            Map.of(),
            List.of(bootstrap));
    return new JvkFrontendHost(kernel, shellTemplate);
  }

  public static void setFrontendOpener(JVK kernel, java.util.function.Function<String, String> opener) {
    kernel.setFrontendOpener(opener);
  }

  public static Path resolveAwtermDir(Path bootstrap) {
    return HostFrontendRegistry.resolveAwtermDir(bootstrap);
  }
}

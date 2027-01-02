package org.espressh.jbox.guest;

import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.espressh.api.JvkSystem;
import org.espressh.jbox.CommandClasspath;
import org.espressh.jbox.Esh;
import org.espressh.jbox.Init;
import org.espressh.jbox.JBoxContext;
import org.espressh.jbox.JBoxHost;
import org.espressh.jbox.coreutils.CommandScope;

/**
 * Isolated Ring 3 Guest adapter for JBox. Only Guest entry points and the persistent Guest applet
 * worker may invoke this class; Ring 0 Host execution paths must never reference this package.
 */
public final class GuestJBox {
  private static volatile CommandScope activeWorkerScope;

  private GuestJBox() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0) throw new IllegalArgumentException("Missing target");
    if (args[0].equals("esh")) {
      Esh.run(Arrays.copyOfRange(args, 1, args.length), guestContext());
      return;
    }
    if (args[0].equals("init")) {
      Init.run(Arrays.copyOfRange(args, 1, args.length), guestContext());
      return;
    }
    if (args[0].equals("shutdown")) {
      JvkSystem.current().requestShutdown();
      return;
    }
    int code = runApplet(args);
    if (code != 0) System.exit(code);
  }

  public static int runApplet(String[] args) {
    return runApplet(Path.of(System.getProperty("user.dir")), args);
  }

  public static int runAppletAt(String[] invocation) {
    if (invocation.length < 2) {
      throw new IllegalArgumentException("Missing command directory or applet");
    }
    return runApplet(Path.of(invocation[0]), Arrays.copyOfRange(invocation, 1, invocation.length));
  }

  public static synchronized void beginApplet(long generation) {
    if (activeWorkerScope != null) {
      throw new IllegalStateException("Applet invocation already active");
    }
    activeWorkerScope = CommandScope.beginManaged(generation);
  }

  public static synchronized boolean interruptApplet(long generation) {
    CommandScope scope = activeWorkerScope;
    return scope != null && scope.interruptManaged(generation);
  }

  public static synchronized void endApplet(long generation) {
    CommandScope scope = activeWorkerScope;
    if (scope == null) return;
    try {
      scope.endManaged(generation);
    } finally {
      activeWorkerScope = null;
    }
  }

  public static JBoxContext guestContext() {
    Map<String, String> env = new LinkedHashMap<>(System.getenv());
    String home = System.getProperty("user.home");
    if ((!env.containsKey("HOME") || env.get("HOME").isBlank()) && home != null && !home.isBlank()) {
      env.put("HOME", home);
    }
    String distProp = System.getProperty("espressh.distribution");
    Path distribution = (distProp == null || distProp.isBlank()) ? null : Path.of(distProp);
    JvkSystem sys = JvkSystem.current();
    return new JBoxContext(
        sys,
        Path.of(System.getProperty("user.dir")),
        env,
        CommandClasspath.parse(System.getProperty("java.class.path"), true),
        distribution,
        System.getProperty("espressh.runtime"),
        System.in,
        System.out,
        System.err,
        false,
        null,
        guestFrontendLauncher(sys));
  }

  private static org.espressh.jbox.FrontendLauncher guestFrontendLauncher(JvkSystem sys) {
    if (!"org.espressh.bootstrap.sys.GuestJvkSystem".equals(sys.getClass().getName())) {
      return null;
    }
    return frontendId -> {
      try {
        var method = sys.getClass().getMethod("openFrontend", String.class);
        return (String) method.invoke(sys, frontendId);
      } catch (java.lang.reflect.InvocationTargetException invoked) {
        Throwable cause = invoked.getCause();
        if (cause instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException(
            cause == null ? "Failed to open frontend" : cause.getMessage(), cause);
      } catch (ReflectiveOperationException unavailable) {
        throw new IllegalStateException("Frontend launcher is unavailable", unavailable);
      }
    };
  }

  private static int runApplet(Path cwd, String[] args) {
    JBoxContext ctx = forApplet(cwd, System.in, System.out, System.err);
    try (var scope = CommandScope.enter()) {
      try {
        scope.checkCancelled();
        return scope.complete(JBoxHost.dispatch(ctx, args));
      } catch (CommandScope.Interrupted interrupted) {
        return scope.complete(130);
      }
    }
  }

  private static JBoxContext forApplet(
      Path cwd, InputStream in, PrintStream out, PrintStream err) {
    return new JBoxContext(
        JvkSystem.current(), cwd, System.getenv(), List.of(), null, null, in, out, err, false, null);
  }
}

package org.espressh.runtime;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.espressh.api.JvkSystem;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.espressh.jbox.JBox;
import org.espressh.jbox.JBoxContext;

/**
 * Trusted Host-side execution path for built-in JBox targets only. Never loads external JARs,
 * arbitrary classes, or reflective launchers. Enabled exclusively at boot time via {@link
 * HostLauncher}.
 */
final class HostRuntime {
  static final String JBOX_CLASS = "org.espressh.jbox.JBox";
  private static final String JBOX_PREFIX = JBOX_CLASS + ":";
  private static final Set<String> ALLOWED_TARGETS =
      Set.of(
          "init", "esh", "shutdown", "true", "false", "echo", "pwd", "cat", "ls", "ps", "top",
          "wc", "head", "tail", "sort", "date", "sleep");

  private HostRuntime() {}

  static boolean isBuiltInJboxBoot(String entryClass, String target) {
    return JBOX_CLASS.equals(entryClass) && ("init".equals(target) || "esh".equals(target));
  }

  static boolean isBuiltInJboxRequest(LaunchRequest request) {
    if (request == null || request.argv().isEmpty()) return false;
    String entry = request.argv().get(0);
    if (!entry.startsWith(JBOX_PREFIX)) return false;
    String target = entry.substring(JBOX_PREFIX.length());
    return ALLOWED_TARGETS.contains(target);
  }

  static String[] extractArgs(List<String> argv) {
    String entry = argv.get(0);
    String target = entry.substring(JBOX_PREFIX.length());
    List<String> out = new ArrayList<>(argv.size());
    out.add(target);
    for (int i = 1; i < argv.size(); i++) {
      out.add(argv.get(i));
    }
    return out.toArray(String[]::new);
  }

  static int runJbox(ProcessRecord process, ProcessIo io, Object sys) throws Exception {
    if (!(sys instanceof JvkProcessApi api)) {
      throw new IllegalStateException("HostRuntime requires JvkProcessApi");
    }
    String[] hostArgs = extractArgs(process.request().argv());
    if (hostArgs.length > 0 && HostPosix.TARGETS.contains(hostArgs[0])) {
      return HostPosix.run(hostArgs[0], hostArgs, process, io);
    }
    JvkSystem hostSys = api.toHostSystem();
    PrintStream out = new PrintStream(io.out(), false, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(io.err(), false, StandardCharsets.UTF_8);
    JBoxContext ctx =
        new JBoxContext(
            hostSys,
            process.request().cwd(),
            process.request().environment(),
            process.request().classpath(),
            process.request().runtimeId(),
            io.in(),
            out,
            err,
            true);
    try {
      return JBox.runHost(hostArgs, ctx);
    } finally {
      out.flush();
      err.flush();
      // Do NOT close borrowed ProcessIo streams; JVK closes pipe ends on termination.
    }
  }
}

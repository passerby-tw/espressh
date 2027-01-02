package org.espressh.runtime;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.espressh.api.JvkSystem;
import org.espressh.core.LaunchRequest;
import org.espressh.core.OptionalLfSource;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.espressh.jbox.JBoxContext;
import org.espressh.jbox.JBoxHost;
import org.espressh.jbox.LineEditor;
import org.espressh.jbox.LineEditorProvider;

/**
 * Trusted Ring 0 Host-side execution path for built-in JBox targets only. Never loads external
 * JARs, arbitrary classes, or reflective launchers, and never references Guest-only entry points.
 * Enabled exclusively at boot time via {@link HostLauncher}.
 */
final class HostRuntime {
  static final String JBOX_CLASS = "org.espressh.jbox.JBox";
  private static final String JBOX_PREFIX = JBOX_CLASS + ":";
  private static final Set<String> ALLOWED_TARGETS =
      Set.of(
          "init", "esh", "shutdown", "true", "false", "echo", "pwd", "cat", "ls", "ps", "top",
          "wc", "head", "tail", "sort", "date", "sleep",
          "mkdir", "touch", "rm", "cp", "mv", "stat",
          "grep", "cut", "uniq");

  private HostRuntime() {}

  static Set<String> allowedTargets() {
    return ALLOWED_TARGETS;
  }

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

  static int runJbox(
      ProcessRecord process,
      ProcessIo io,
      Object sys,
      Path distribution,
      LineEditorProvider lineEditorProvider)
      throws Exception {
    if (!(sys instanceof JvkProcessApi api)) {
      throw new IllegalStateException("HostRuntime requires JvkProcessApi");
    }
    String[] hostArgs = extractArgs(process.request().argv());
    JvkSystem hostSys = api.toHostSystem();
    InputStream safeIn = new NonClosingInputStream(io.in());
    NonClosingOutputStream safeOutStream = new NonClosingOutputStream(io.out());
    NonClosingOutputStream safeErrStream = new NonClosingOutputStream(io.err());
    PrintStream out = new PrintStream(safeOutStream, false, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(safeErrStream, false, StandardCharsets.UTF_8);
    LineEditor.OptionalLfConsumer optionalLf =
        io.in() instanceof OptionalLfSource source
            ? source::consumeLfIfReady
            : LineEditor.OptionalLfConsumer.forStream(io.in());
    LineEditor editor = null;
    try {
      if (hostArgs.length > 0 && "esh".equals(hostArgs[0])) {
        editor =
            lineEditorProvider != null
                ? lineEditorProvider.create(safeIn, safeOutStream, optionalLf)
                : new org.espressh.jbox.ShellLineEditor(safeIn, safeOutStream, optionalLf);
      }
      JBoxContext ctx =
          new JBoxContext(
              hostSys,
              process.request().cwd(),
              process.request().environment(),
              process.request().classpath(),
              distribution,
              process.request().runtimeId(),
              safeIn,
              out,
              err,
              true,
              editor,
              hostArgs.length > 0 && "esh".equals(hostArgs[0]) ? api.frontendLauncher() : null);
      return JBoxHost.run(hostArgs, ctx);
    } finally {
      if (editor != null) {
        try {
          editor.close();
        } catch (IOException ignored) {
          // Underlying borrowed streams are owned by JVK.
        }
      }
      out.flush();
      err.flush();
      // Do NOT close borrowed ProcessIo streams; JVK closes pipe ends on termination.
    }
  }

  private static final class NonClosingInputStream extends FilterInputStream {
    NonClosingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public void close() {
      // Borrowed stream is owned by JVK; do not close here.
    }
  }

  private static final class NonClosingOutputStream extends FilterOutputStream {
    NonClosingOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      out.flush();
      // Borrowed stream is owned by JVK; do not close here.
    }
  }
}

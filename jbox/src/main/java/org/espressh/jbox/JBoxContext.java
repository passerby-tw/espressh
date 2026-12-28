package org.espressh.jbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.espressh.api.JvkSystem;

/**
 * Explicit per-execution environment for JBox entry points and applets. Guest paths construct this
 * from JVM globals via {@link #guest()}; Host paths pass caller-bound JVK resources directly so
 * concurrent JVPs never share mutable static state or touch System streams / user.dir.
 */
public record JBoxContext(
    JvkSystem sys,
    Path cwd,
    Map<String, String> env,
    List<Path> classpath,
    String runtimeId,
    InputStream in,
    PrintStream out,
    PrintStream err,
    boolean hostMode,
    LineInput lineInput) {
  /** Optional interactive line editor hook (e.g. JLine on HostRuntime). */
  public interface LineInput {
    /** Returns the next line (empty string on interrupt), or {@code null} on EOF. */
    String readLine(String prompt) throws IOException;
  }

  public JBoxContext(
      JvkSystem sys,
      Path cwd,
      Map<String, String> env,
      List<Path> classpath,
      String runtimeId,
      InputStream in,
      PrintStream out,
      PrintStream err,
      boolean hostMode) {
    this(sys, cwd, env, classpath, runtimeId, in, out, err, hostMode, null);
  }

  public JBoxContext {
    Objects.requireNonNull(sys);
    Objects.requireNonNull(cwd);
    env = Map.copyOf(Objects.requireNonNull(env));
    classpath = List.copyOf(Objects.requireNonNull(classpath));
    Objects.requireNonNull(in);
    Objects.requireNonNull(out);
    Objects.requireNonNull(err);
  }

  static JBoxContext guest() {
    return new JBoxContext(
        JvkSystem.current(),
        Path.of(System.getProperty("user.dir")),
        System.getenv(),
        CommandClasspath.parse(System.getProperty("java.class.path"), true),
        System.getProperty("espressh.runtime"),
        System.in,
        System.out,
        System.err,
        false);
  }

  static JBoxContext forApplet(Path cwd, InputStream in, PrintStream out, PrintStream err) {
    return new JBoxContext(
        JvkSystem.current(),
        cwd,
        System.getenv(),
        List.of(),
        null,
        in,
        out,
        err,
        false);
  }
}

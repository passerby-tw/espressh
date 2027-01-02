package org.espressh.jbox;

import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.espressh.api.JvkSystem;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.spi.FsContext;

/**
 * Explicit per-execution environment for JBox entry points and applets. Holds zero JVM global
 * stream or system-property reads; Guest global bridging lives exclusively in {@code
 * org.espressh.jbox.guest.GuestJBox}.
 */
public record JBoxContext(
    JvkSystem sys,
    Path cwd,
    Map<String, String> env,
    List<Path> classpath,
    Path distribution,
    String runtimeId,
    InputStream in,
    PrintStream out,
    PrintStream err,
    boolean hostMode,
    LineEditor lineEditor,
    FrontendLauncher frontendLauncher) implements FsContext {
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
    this(sys, cwd, env, classpath, null, runtimeId, in, out, err, hostMode, null, null);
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
      boolean hostMode,
      LineEditor lineEditor) {
    this(sys, cwd, env, classpath, null, runtimeId, in, out, err, hostMode, lineEditor, null);
  }

  public JBoxContext(
      JvkSystem sys,
      Path cwd,
      Map<String, String> env,
      List<Path> classpath,
      Path distribution,
      String runtimeId,
      InputStream in,
      PrintStream out,
      PrintStream err,
      boolean hostMode,
      LineEditor lineEditor) {
    this(sys, cwd, env, classpath, distribution, runtimeId, in, out, err, hostMode, lineEditor, null);
  }

  public JBoxContext {
    Objects.requireNonNull(sys);
    Objects.requireNonNull(cwd);
    env = Map.copyOf(Objects.requireNonNull(env));
    classpath = List.copyOf(Objects.requireNonNull(classpath));
    if (distribution != null) {
      distribution = distribution.toAbsolutePath().normalize();
    }
    Objects.requireNonNull(in);
    Objects.requireNonNull(out);
    Objects.requireNonNull(err);
  }

  @Override
  public Path resolve(String path) {
    return cwd.resolve(Objects.requireNonNull(path));
  }

  @Override
  public boolean isInterrupted() {
    CommandScope scope = CommandScope.current();
    return scope != null ? scope.isCancelled() : Thread.currentThread().isInterrupted();
  }
}

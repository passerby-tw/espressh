package org.espressh.jbox;

import java.util.Arrays;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.coreutils.CoreutilsRegistry;
import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

/**
 * Pure Ring 0 Host dispatcher for JBox (and shared applet dispatch table for Ring 3 Guest).
 * Contains zero references to JVM global streams, system properties, {@code System.exit}, {@code
 * ProcessBuilder}, or {@code org.espressh.jbox.guest}.
 */
public final class JBoxHost {
  private JBoxHost() {}

  public static int run(String[] args, JBoxContext ctx) throws Exception {
    if (args.length == 0) throw new IllegalArgumentException("Missing target");
    try (var scope = CommandScope.enter()) {
      try {
        scope.checkCancelled();
        if (args[0].equals("esh")) {
          Esh.run(Arrays.copyOfRange(args, 1, args.length), ctx);
          return scope.complete(0);
        }
        if (args[0].equals("init")) {
          Init.run(Arrays.copyOfRange(args, 1, args.length), ctx);
          return scope.complete(0);
        }
        if (args[0].equals("shutdown")) {
          ctx.sys().requestShutdown();
          return scope.complete(0);
        }
        return scope.complete(dispatch(ctx, args));
      } catch (CommandScope.Interrupted | InterruptedException interrupted) {
        if (interrupted instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        return scope.complete(130);
      }
    }
  }

  public static int dispatch(JBoxContext ctx, String[] args) {
    if (args.length == 0) throw new IllegalArgumentException("Missing applet");
    String[] subArgs = Arrays.copyOfRange(args, 1, args.length);
    Applet<FsContext> coreutil = CoreutilsRegistry.find(args[0]);
    if (coreutil != null) {
      try {
        return coreutil.run(subArgs, ctx);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return 130;
      }
    }
    return switch (args[0]) {
      case "true" -> 0;
      case "false" -> 1;
      case "echo" -> {
        ctx.out().println(String.join(" ", subArgs));
        ctx.out().flush();
        yield 0;
      }
      case "pwd" -> {
        if (args.length != 1) {
          ctx.err().println("pwd: unsupported arguments");
          ctx.err().flush();
          yield 2;
        }
        ctx.out().println(ctx.cwd());
        ctx.out().flush();
        yield 0;
      }
      case "ps", "top" -> ProcessView.run(args, ctx.sys(), ctx.in(), ctx.out(), ctx.err());
      default -> throw new IllegalArgumentException("ENTRY_NOT_FOUND: " + args[0]);
    };
  }
}

package org.espressh.jbox;

import java.util.Arrays;
import org.espressh.jbox.coreutils.Cat;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.coreutils.Cp;
import org.espressh.jbox.coreutils.Cut;
import org.espressh.jbox.coreutils.DateCmd;
import org.espressh.jbox.coreutils.Grep;
import org.espressh.jbox.coreutils.Head;
import org.espressh.jbox.coreutils.Listing;
import org.espressh.jbox.coreutils.Mkdir;
import org.espressh.jbox.coreutils.Mv;
import org.espressh.jbox.coreutils.Rm;
import org.espressh.jbox.coreutils.Sleep;
import org.espressh.jbox.coreutils.Sort;
import org.espressh.jbox.coreutils.Stat;
import org.espressh.jbox.coreutils.Tail;
import org.espressh.jbox.coreutils.Touch;
import org.espressh.jbox.coreutils.Uniq;
import org.espressh.jbox.coreutils.Wc;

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
      } catch (CommandScope.Interrupted interrupted) {
        return scope.complete(130);
      }
    }
  }

  public static int dispatch(JBoxContext ctx, String[] args) {
    if (args.length == 0) throw new IllegalArgumentException("Missing applet");
    String[] subArgs = Arrays.copyOfRange(args, 1, args.length);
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
      case "cat" -> Cat.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "ls" -> Listing.run(ctx.cwd(), subArgs, ctx.out(), ctx.err());
      case "wc" -> Wc.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "head" -> Head.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "tail" -> Tail.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "sort" -> Sort.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "date" -> DateCmd.run(ctx.cwd(), subArgs, ctx.out(), ctx.err());
      case "sleep" -> Sleep.run(subArgs, ctx.err());
      case "mkdir" -> Mkdir.run(ctx.cwd(), subArgs, ctx.err());
      case "touch" -> Touch.run(ctx.cwd(), subArgs, ctx.err());
      case "rm" -> Rm.run(ctx.cwd(), subArgs, ctx.err());
      case "cp" -> Cp.run(ctx.cwd(), subArgs, ctx.err());
      case "mv" -> Mv.run(ctx.cwd(), subArgs, ctx.err());
      case "stat" -> Stat.run(ctx.cwd(), subArgs, ctx.out(), ctx.err());
      case "grep" -> Grep.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "cut" -> Cut.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "uniq" -> Uniq.run(ctx.cwd(), subArgs, ctx.in(), ctx.out(), ctx.err());
      case "ps", "top" -> ProcessView.run(args, ctx.sys(), ctx.in(), ctx.out(), ctx.err());
      default -> throw new IllegalArgumentException("ENTRY_NOT_FOUND: " + args[0]);
    };
  }
}

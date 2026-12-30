package org.espressh.jbox;

import java.util.Arrays;
import org.espressh.jbox.coreutils.Cat;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.coreutils.Listing;

/**
 * Pure Ring 0 Host dispatcher for JBox. Contains zero references to JVM global streams, system
 * properties, {@code System.exit}, {@code ProcessBuilder}, or {@code org.espressh.jbox.guest}.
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
    return switch (args[0]) {
      case "true" -> 0;
      case "false" -> 1;
      case "echo" -> {
        ctx.out().println(String.join(" ", Arrays.copyOfRange(args, 1, args.length)));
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
      case "cat" ->
          Cat.run(
              ctx.cwd(),
              Arrays.copyOfRange(args, 1, args.length),
              ctx.in(),
              ctx.out(),
              ctx.err());
      case "ls" ->
          Listing.run(ctx.cwd(), Arrays.copyOfRange(args, 1, args.length), ctx.out(), ctx.err());
      case "ps", "top" -> ProcessView.run(args, ctx.sys(), ctx.in(), ctx.out(), ctx.err());
      default -> throw new IllegalArgumentException("ENTRY_NOT_FOUND: " + args[0]);
    };
  }
}

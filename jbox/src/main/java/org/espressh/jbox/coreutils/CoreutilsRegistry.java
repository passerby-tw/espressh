package org.espressh.jbox.coreutils;

import java.util.Set;
import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

/**
 * Pure-JDK lookup for built-in {@code org.espressh.jbox.coreutils} {@link Applet} implementations.
 * Holds zero mutable static state and zero {@code jvk-api} dependencies.
 */
public final class CoreutilsRegistry {
  private static final Set<String> NAMES =
      Set.of(
          "cat", "ls", "wc", "head", "tail", "sort", "date", "sleep",
          "mkdir", "touch", "rm", "cp", "mv", "stat",
          "grep", "cut", "uniq");

  private CoreutilsRegistry() {}

  public static Set<String> names() {
    return NAMES;
  }

  public static Applet<FsContext> find(String name) {
    if (name == null) return null;
    return switch (name) {
      case "cat" -> new Cat();
      case "ls" -> new Listing();
      case "wc" -> new Wc();
      case "head" -> new Head();
      case "tail" -> new Tail();
      case "sort" -> new Sort();
      case "date" -> new DateCmd();
      case "sleep" -> (args, ctx) -> new Sleep().run(args, ctx);
      case "mkdir" -> new Mkdir();
      case "touch" -> new Touch();
      case "rm" -> new Rm();
      case "cp" -> new Cp();
      case "mv" -> new Mv();
      case "stat" -> new Stat();
      case "grep" -> new Grep();
      case "cut" -> new Cut();
      case "uniq" -> new Uniq();
      default -> null;
    };
  }
}

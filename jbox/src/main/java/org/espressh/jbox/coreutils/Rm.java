package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Pure Java NIO {@code rm} utility. Never follows symbolic links when removing directory trees and
 * refuses {@code .}, {@code ..}, and {@code /}.
 */
public final class Rm implements Applet<FsContext> {
  public Rm() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, err));
  }

  public static int run(Path cwd, String[] args, PrintStream err) {
    boolean force = false;
    boolean recursive = false;
    boolean emptyDir = false;
    boolean options = true;
    List<String> operands = new ArrayList<>();

    for (String arg : args) {
      CommandScope.check();
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        for (int i = 1; i < arg.length(); i++) {
          char flag = arg.charAt(i);
          switch (flag) {
            case 'f' -> force = true;
            case 'r', 'R' -> recursive = true;
            case 'd' -> emptyDir = true;
            default -> {
              err.println("rm: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.isEmpty()) {
      if (force) return 0;
      err.println("rm: missing operand");
      err.flush();
      return 2;
    }

    int status = 0;
    for (String operand : operands) {
      CommandScope.check();
      try {
        Path target = CoreutilsIo.resolveOperand(cwd, operand);
        if (CoreutilsIo.isProtectedDotOrRoot(operand, target)) {
          err.println("rm: refusing to remove '.' / '..' / root: " + operand);
          err.flush();
          status = 1;
          continue;
        }
        BasicFileAttributes attrs;
        try {
          attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
          if (force) continue;
          throw missing;
        }

        if (attrs.isDirectory()) {
          if (recursive) {
            status |= deleteTree(target, force, err);
          } else if (emptyDir) {
            Files.delete(target);
          } else {
            err.println("rm: " + operand + ": Is a directory");
            err.flush();
            status = 1;
          }
        } else {
          Files.delete(target);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("rm: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }
    return status;
  }

  private static int deleteTree(Path dir, boolean force, PrintStream err) {
    CommandScope.check();
    int status = 0;
    List<Path> children;
    try (Stream<Path> list = Files.list(dir)) {
      children = list.toList();
    } catch (NoSuchFileException missing) {
      if (force) return 0;
      err.println("rm: " + dir + ": " + missing.getMessage());
      err.flush();
      return 1;
    } catch (IOException failure) {
      CommandScope.check();
      err.println("rm: " + dir + ": " + failure.getMessage());
      err.flush();
      return 1;
    }

    for (Path child : children) {
      CommandScope.check();
      try {
        BasicFileAttributes attrs =
            Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isDirectory()) {
          status |= deleteTree(child, force, err);
        } else {
          Files.delete(child);
        }
      } catch (NoSuchFileException missing) {
        if (!force) {
          err.println("rm: " + child + ": " + missing.getMessage());
          err.flush();
          status = 1;
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("rm: " + child + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    CommandScope.check();
    try {
      Files.delete(dir);
    } catch (NoSuchFileException missing) {
      if (!force) {
        err.println("rm: " + dir + ": " + missing.getMessage());
        err.flush();
        status = 1;
      }
    } catch (IOException failure) {
      CommandScope.check();
      err.println("rm: " + dir + ": " + failure.getMessage());
      err.flush();
      status = 1;
    }
    return status;
  }
}

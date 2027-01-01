package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Pure Java NIO {@code mkdir} utility. Relative operands resolve against explicit {@code cwd}. */
public final class Mkdir implements Applet<FsContext> {
  public Mkdir() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, err));
  }

  public static int run(Path cwd, String[] args, PrintStream err) {
    boolean parents = false;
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
          if (flag == 'p') {
            parents = true;
          } else {
            err.println("mkdir: unsupported option: -" + flag);
            err.flush();
            return 2;
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.isEmpty()) {
      err.println("mkdir: missing operand");
      err.flush();
      return 2;
    }

    int status = 0;
    for (String operand : operands) {
      CommandScope.check();
      try {
        Path target = CoreutilsIo.resolveOperand(cwd, operand);
        if (parents) {
          if (Files.isDirectory(target)) {
            continue;
          }
          if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(operand);
          }
          Files.createDirectories(target);
        } else {
          Files.createDirectory(target);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("mkdir: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }
    return status;
  }
}

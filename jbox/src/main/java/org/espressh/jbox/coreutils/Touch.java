package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Pure Java NIO {@code touch} utility. Relative operands resolve against explicit {@code cwd}. */
public final class Touch implements Applet<FsContext> {
  public Touch() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, err));
  }

  public static int run(Path cwd, String[] args, PrintStream err) {
    boolean noCreate = false;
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
          if (flag == 'c') {
            noCreate = true;
          } else {
            err.println("touch: unsupported option: -" + flag);
            err.flush();
            return 2;
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.isEmpty()) {
      err.println("touch: missing file operand");
      err.flush();
      return 2;
    }

    FileTime now = FileTime.from(Instant.now());
    int status = 0;
    for (String operand : operands) {
      CommandScope.check();
      try {
        Path target = CoreutilsIo.resolveOperand(cwd, operand);
        if (Files.exists(target)) {
          Files.setLastModifiedTime(target, now);
        } else if (!noCreate) {
          try (OutputStream created =
              Files.newOutputStream(
                  target, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            // Ensure file exists without truncating concurrent content.
          }
          Files.setLastModifiedTime(target, now);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("touch: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }
    return status;
  }
}

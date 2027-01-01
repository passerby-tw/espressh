package org.espressh.jbox.coreutils;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

/** Pure Java NIO cat utility. Never accesses JVM global streams or JvkSystem. */
public final class Cat implements Applet<FsContext> {
  public Cat() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    List<String> files = new ArrayList<>();
    boolean options = true;
    for (String arg : args) {
      CommandScope.check();
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && !arg.equals("-")) {
        err.println("cat: unsupported option: " + arg);
        return 2;
      }
      files.add(arg);
    }
    if (files.isEmpty()) files.add("-");
    int status = 0;
    for (String file : files) {
      CommandScope.check();
      if (out.checkError()) break;
      try {
        if (file.equals("-")) copy(CommandScope.input(in), out);
        else
          try (InputStream input = Files.newInputStream(cwd.resolve(file))) {
            copy(input, out);
          }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("cat: " + file + ": " + failure.getMessage());
        status = 1;
      }
    }
    CommandScope.check();
    out.flush();
    CommandScope.check();
    return status;
  }

  private static void copy(InputStream input, PrintStream out) throws IOException {
    // ChannelInputStream.transferTo probes an unsupported native file type in
    // EspressoLibs. Standard bulk reads preserve streaming without that fast path.
    byte[] buffer = new byte[8192];
    while (true) {
      CommandScope.check();
      int length = input.read(buffer);
      CommandScope.check();
      if (length == -1) return;
      out.write(buffer, 0, length);
      if (out.checkError()) return;
      CommandScope.check();
    }
  }
}

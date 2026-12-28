package org.espressh.runtime;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.jline.builtins.PosixCommands;

/**
 * Whitelist-only HostRuntime adapter for {@code org.jline.builtins.PosixCommands}. Never mutates
 * JVM globals, never closes borrowed {@link ProcessIo} streams, and never initializes a Polyglot
 * Engine or Espresso Guest Context.
 */
final class HostPosix {
  static final Set<String> TARGETS = Set.of("wc", "head", "tail", "sort", "date", "sleep");

  private HostPosix() {}

  static int run(String target, String[] argv, ProcessRecord process, ProcessIo io) {
    InputStream borrowedIn = new NonClosingInputStream(io.in());
    PrintStream borrowedOut =
        new PrintStream(new NonClosingOutputStream(io.out()), false, StandardCharsets.UTF_8);
    PrintStream borrowedErr =
        new PrintStream(new NonClosingOutputStream(io.err()), false, StandardCharsets.UTF_8);
    PosixCommands.Context ctx =
        new PosixCommands.Context(
            borrowedIn,
            borrowedOut,
            borrowedErr,
            process.request().cwd(),
            null,
            process.request().environment()::get);
    try {
      if (Thread.currentThread().isInterrupted()) {
        return 130;
      }
      switch (target) {
        case "wc" -> PosixCommands.wc(ctx, argv);
        case "head" -> PosixCommands.head(ctx, argv);
        case "tail" -> PosixCommands.tail(ctx, argv);
        case "sort" -> PosixCommands.sort(ctx, argv);
        case "date" -> PosixCommands.date(ctx, argv);
        case "sleep" -> PosixCommands.sleep(ctx, argv);
        default -> throw new IllegalArgumentException("Unsupported POSIX target: " + target);
      }
      borrowedOut.flush();
      borrowedErr.flush();
      return Thread.currentThread().isInterrupted() ? 130 : 0;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return 130;
    } catch (Exception failure) {
      if (Thread.currentThread().isInterrupted()) {
        return 130;
      }
      String msg = failure.getMessage();
      borrowedErr.println(target + ": " + (msg == null || msg.isBlank() ? failure : msg));
      borrowedErr.flush();
      return 1;
    } finally {
      borrowedOut.flush();
      borrowedErr.flush();
    }
  }

  private static final class NonClosingInputStream extends FilterInputStream {
    NonClosingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public void close() {
      // Borrowed stream is owned by JVK; do not close here.
    }
  }

  private static final class NonClosingOutputStream extends FilterOutputStream {
    NonClosingOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      out.flush();
      // Borrowed stream is owned by JVK; do not close here.
    }
  }
}

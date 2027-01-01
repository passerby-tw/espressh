package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.IoContext;

import java.io.PrintStream;

/**
 * Pure Java cooperatively interruptible {@code sleep} utility. Supports integer or decimal
 * durations with optional {@code s}, {@code m}, {@code h}, or {@code d} suffixes. Checks {@link
 * CommandScope} in bounded slices and translates thread interruption to {@link
 * CommandScope.Interrupted} (exit code {@code 130}).
 */
public final class Sleep implements Applet<IoContext> {
  private static final long SLICE_NANOS = 50_000_000L; // 50 ms cooperative slice

  public Sleep() {}

  @Override
  public int run(String[] args, IoContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(args, err));
  }

  public static int run(String[] args, PrintStream err) {
    boolean options = true;
    int operands = 0;
    double totalSeconds = 0.0;

    for (String arg : args) {
      CommandScope.check();
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        err.println("sleep: unsupported option: " + arg);
        err.flush();
        return 2;
      }
      double parsed = parseSeconds(arg, err);
      if (parsed < 0.0) {
        return 2;
      }
      totalSeconds += parsed;
      operands++;
    }

    if (operands == 0) {
      err.println("sleep: missing operand");
      err.flush();
      return 2;
    }

    long totalNanos =
        totalSeconds >= (Long.MAX_VALUE / 1_000_000_000.0)
            ? Long.MAX_VALUE
            : Math.round(totalSeconds * 1_000_000_000.0);
    if (totalNanos <= 0L) {
      CommandScope.check();
      return 0;
    }

    long start = System.nanoTime();
    long elapsed = 0L;
    while (elapsed < totalNanos) {
      CommandScope.check();
      long remaining = totalNanos - elapsed;
      long waitNanos = Math.min(SLICE_NANOS, remaining);
      long millis = waitNanos / 1_000_000L;
      int nanos = (int) (waitNanos % 1_000_000L);
      try {
        Thread.sleep(millis, nanos);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new CommandScope.Interrupted();
      }
      CommandScope.check();
      elapsed = System.nanoTime() - start;
    }
    return 0;
  }

  private static double parseSeconds(String raw, PrintStream err) {
    if (raw == null || raw.isEmpty()) {
      err.println("sleep: invalid time interval: ''");
      err.flush();
      return -1.0;
    }
    double multiplier = 1.0;
    String numberPart = raw;
    char last = raw.charAt(raw.length() - 1);
    if (Character.isLetter(last)) {
      numberPart = raw.substring(0, raw.length() - 1);
      switch (last) {
        case 's' -> multiplier = 1.0;
        case 'm' -> multiplier = 60.0;
        case 'h' -> multiplier = 3600.0;
        case 'd' -> multiplier = 86400.0;
        default -> {
          err.println("sleep: invalid time interval: " + raw);
          err.flush();
          return -1.0;
        }
      }
    }
    if (numberPart.isEmpty()) {
      err.println("sleep: invalid time interval: " + raw);
      err.flush();
      return -1.0;
    }
    try {
      double val = Double.parseDouble(numberPart);
      if (!Double.isFinite(val) || val < 0.0) {
        throw new NumberFormatException();
      }
      return val * multiplier;
    } catch (NumberFormatException invalid) {
      err.println("sleep: invalid time interval: " + raw);
      err.flush();
      return -1.0;
    }
  }
}

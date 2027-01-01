package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java NIO {@code head} utility. Streams raw bytes in fixed 8 KB chunks with O(1) heap usage
 * and exits immediately once the requested line or byte count is reached—never buffering full
 * lines even when a single line exceeds 64 MB.
 */
public final class Head implements Applet<FsContext> {
  public Head() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    long count = 10L;
    boolean byteMode = false;
    Boolean headers = null;
    boolean options = true;
    List<String> operands = new ArrayList<>();

    for (int i = 0; i < args.length; i++) {
      CommandScope.check();
      String arg = args[i];
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        if (isDigits(arg.substring(1))) {
          count = parseNonNegative(arg.substring(1), err);
          if (count < 0) return 2;
          byteMode = false;
          continue;
        }
        int pos = 1;
        while (pos < arg.length()) {
          char flag = arg.charAt(pos);
          switch (flag) {
            case 'q' -> {
              headers = Boolean.FALSE;
              pos++;
            }
            case 'v' -> {
              headers = Boolean.TRUE;
              pos++;
            }
            case 'n', 'c' -> {
              String val;
              if (pos + 1 < arg.length()) {
                val = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                val = args[++i];
                pos = arg.length();
              } else {
                err.println("head: option requires an argument: -" + flag);
                err.flush();
                return 2;
              }
              count = parseNonNegative(val, err);
              if (count < 0) return 2;
              byteMode = (flag == 'c');
            }
            default -> {
              err.println("head: unsupported option: -" + flag);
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
      operands.add("-");
    }

    boolean printHeader =
        headers != null ? headers.booleanValue() : operands.size() > 1;
    int status = 0;
    boolean firstHeader = true;

    for (String operand : operands) {
      CommandScope.check();
      try {
        if (operand.equals("-")) {
          if (printHeader) {
            if (!firstHeader) out.println();
            out.println("==> standard input <==");
            firstHeader = false;
          }
          if (byteMode) {
            copyBytes(CommandScope.input(in), out, count);
          } else {
            copyLinesUnbuffered(CommandScope.input(in), out, count);
          }
        } else {
          Path path = CoreutilsIo.resolveOperand(cwd, operand);
          if (Files.isDirectory(path)) {
            err.println("head: " + operand + ": Is a directory");
            err.flush();
            status = 1;
            continue;
          }
          try (InputStream fileIn = Files.newInputStream(path)) {
            if (printHeader) {
              if (!firstHeader) out.println();
              out.println("==> " + operand + " <==");
              firstHeader = false;
            }
            if (byteMode) {
              copyBytes(fileIn, out, count);
            } else {
              copyLines(fileIn, out, count);
            }
          }
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("head: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    CommandScope.check();
    out.flush();
    return status;
  }

  private static void copyBytes(InputStream input, PrintStream out, long remaining)
      throws IOException {
    if (remaining <= 0) return;
    byte[] buffer = new byte[CoreutilsIo.CHUNK_BYTES];
    long left = remaining;
    while (left > 0) {
      CommandScope.check();
      int toRead = (int) Math.min(buffer.length, left);
      int read = input.read(buffer, 0, toRead);
      CommandScope.check();
      if (read == -1) return;
      out.write(buffer, 0, read);
      if (out.checkError()) return;
      left -= read;
    }
  }

  /**
   * Reads borrowed {@code stdin} without pre-buffering past the {@code maxLines}-th {@code '\n'} so
   * unread bytes remain in VTS / upstream stream for subsequent foreground commands.
   */
  private static void copyLinesUnbuffered(InputStream input, PrintStream out, long maxLines)
      throws IOException {
    if (maxLines <= 0) return;
    byte[] outBuf = new byte[CoreutilsIo.CHUNK_BYTES];
    int outPos = 0;
    long linesSeen = 0;
    while (linesSeen < maxLines) {
      CommandScope.check();
      int b = input.read();
      CommandScope.check();
      if (b == -1) break;
      outBuf[outPos++] = (byte) b;
      if (b == '\n') {
        linesSeen++;
      }
      if (outPos == outBuf.length || b == '\n') {
        out.write(outBuf, 0, outPos);
        outPos = 0;
        out.flush();
        if (out.checkError()) return;
      }
    }
    if (outPos > 0) {
      out.write(outBuf, 0, outPos);
      out.flush();
    }
  }

  private static void copyLines(InputStream input, PrintStream out, long maxLines)
      throws IOException {
    if (maxLines <= 0) return;
    byte[] buffer = new byte[CoreutilsIo.CHUNK_BYTES];
    long linesSeen = 0;
    while (linesSeen < maxLines) {
      CommandScope.check();
      int read = input.read(buffer);
      CommandScope.check();
      if (read == -1) return;
      int writeLen = read;
      for (int i = 0; i < read; i++) {
        if (buffer[i] == (byte) '\n') {
          linesSeen++;
          if (linesSeen == maxLines) {
            writeLen = i + 1;
            break;
          }
        }
      }
      out.write(buffer, 0, writeLen);
      if (out.checkError()) return;
    }
  }

  private static boolean isDigits(String s) {
    if (s.isEmpty()) return false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') return false;
    }
    return true;
  }

  private static long parseNonNegative(String raw, PrintStream err) {
    try {
      if (raw.startsWith("+") || raw.startsWith("-")) {
        throw new NumberFormatException();
      }
      long value = Long.parseLong(raw);
      if (value < 0) throw new NumberFormatException();
      return value;
    } catch (NumberFormatException invalid) {
      err.println("head: invalid count: " + raw);
      err.flush();
      return -1L;
    }
  }
}

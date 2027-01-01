package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java NIO {@code tail} utility. For regular files, scans backwards via {@link
 * SeekableByteChannel} in 8 KB blocks with O(1) heap usage (never loading whole files or >64 MB
 * single lines into memory). For non-seekable streams ({@code stdin}), buffers up to 16 MB in RAM
 * and spills larger streams to a temporary file deleted on exit.
 */
public final class Tail implements Applet<FsContext> {
  private static final int STREAM_SPILL_THRESHOLD = 4 * 1024 * 1024;

  public Tail() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  private record CountSpec(long count, boolean fromStart) {}

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    long count = 10L;
    boolean fromStart = false;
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
          CountSpec parsed = parseSpec(arg.substring(1), err);
          if (parsed == null) return 2;
          count = parsed.count();
          fromStart = parsed.fromStart();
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
                err.println("tail: option requires an argument: -" + flag);
                err.flush();
                return 2;
              }
              CountSpec parsed = parseSpec(val, err);
              if (parsed == null) return 2;
              count = parsed.count();
              fromStart = parsed.fromStart();
              byteMode = (flag == 'c');
            }
            default -> {
              err.println("tail: unsupported option: -" + flag);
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
          tailStream(CommandScope.input(in), out, count, fromStart, byteMode);
        } else {
          Path path = CoreutilsIo.resolveOperand(cwd, operand);
          if (Files.isDirectory(path)) {
            err.println("tail: " + operand + ": Is a directory");
            err.flush();
            status = 1;
            continue;
          }
          if (Files.isRegularFile(path)) {
            try (SeekableByteChannel channel =
                Files.newByteChannel(path, StandardOpenOption.READ)) {
              if (printHeader) {
                if (!firstHeader) out.println();
                out.println("==> " + operand + " <==");
                firstHeader = false;
              }
              tailSeekable(channel, out, count, fromStart, byteMode);
            }
          } else {
            try (InputStream fileIn = Files.newInputStream(path)) {
              if (printHeader) {
                if (!firstHeader) out.println();
                out.println("==> " + operand + " <==");
                firstHeader = false;
              }
              tailStream(fileIn, out, count, fromStart, byteMode);
            }
          }
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("tail: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    CommandScope.check();
    out.flush();
    return status;
  }

  private static void tailSeekable(
      SeekableByteChannel channel,
      PrintStream out,
      long count,
      boolean fromStart,
      boolean byteMode)
      throws IOException {
    long size = channel.size();
    if (size == 0) return;

    if (fromStart) {
      if (byteMode) {
        long startOffset = count <= 1 ? 0L : Math.min(size, count - 1L);
        streamChannelFrom(channel, startOffset, out);
      } else {
        streamChannelFromLine(channel, count, out);
      }
      return;
    }

    if (count <= 0) return;

    if (byteMode) {
      long startOffset = count >= size ? 0L : size - count;
      streamChannelFrom(channel, startOffset, out);
      return;
    }

    // Scan backwards from size - 2 so an optional final trailing '\n' at size - 1 does not count
    // as an extra blank line.
    long scanEndExclusive = size - 1L;
    long newlinesFound = 0L;
    long startOffset = 0L;
    byte[] raw = new byte[CoreutilsIo.CHUNK_BYTES];
    ByteBuffer buf = ByteBuffer.wrap(raw);
    long cursor = scanEndExclusive;

    outer:
    while (cursor > 0) {
      CommandScope.check();
      int blockLen = (int) Math.min(raw.length, cursor);
      long blockStart = cursor - blockLen;
      channel.position(blockStart);
      buf.clear();
      buf.limit(blockLen);
      while (buf.hasRemaining()) {
        int n = channel.read(buf);
        if (n < 0) break;
      }
      int actual = buf.position();
      for (int i = actual - 1; i >= 0; i--) {
        if (raw[i] == (byte) '\n') {
          newlinesFound++;
          if (newlinesFound == count) {
            startOffset = blockStart + i + 1;
            break outer;
          }
        }
      }
      cursor = blockStart;
    }

    streamChannelFrom(channel, startOffset, out);
  }

  private static void streamChannelFrom(
      SeekableByteChannel channel, long startOffset, PrintStream out) throws IOException {
    channel.position(startOffset);
    byte[] raw = new byte[CoreutilsIo.CHUNK_BYTES];
    ByteBuffer buf = ByteBuffer.wrap(raw);
    while (true) {
      CommandScope.check();
      buf.clear();
      int read = channel.read(buf);
      CommandScope.check();
      if (read == -1) return;
      if (read > 0) {
        out.write(raw, 0, read);
        if (out.checkError()) return;
      }
    }
  }

  private static void streamChannelFromLine(
      SeekableByteChannel channel, long startLine, PrintStream out) throws IOException {
    channel.position(0L);
    long skipNewlines = startLine <= 1 ? 0L : startLine - 1L;
    byte[] raw = new byte[CoreutilsIo.CHUNK_BYTES];
    ByteBuffer buf = ByteBuffer.wrap(raw);
    long seen = 0L;
    while (true) {
      CommandScope.check();
      buf.clear();
      int read = channel.read(buf);
      CommandScope.check();
      if (read == -1) return;
      if (seen >= skipNewlines) {
        out.write(raw, 0, read);
      } else {
        for (int i = 0; i < read; i++) {
          if (raw[i] == (byte) '\n') {
            seen++;
            if (seen == skipNewlines) {
              if (i + 1 < read) {
                out.write(raw, i + 1, read - (i + 1));
              }
              break;
            }
          }
        }
      }
      if (out.checkError()) return;
    }
  }

  private static void tailStream(
      InputStream input, PrintStream out, long count, boolean fromStart, boolean byteMode)
      throws IOException {
    if (fromStart) {
      if (byteMode) {
        skipAndCopyBytes(input, out, count <= 1 ? 0L : count - 1L);
      } else {
        skipAndCopyLines(input, out, count <= 1 ? 0L : count - 1L);
      }
      return;
    }

    if (count <= 0) {
      drainStream(input);
      return;
    }

    ByteArrayOutputStream mem = new ByteArrayOutputStream(8192);
    Path spillFile = null;
    OutputStream spillOut = null;
    byte[] chunk = new byte[CoreutilsIo.CHUNK_BYTES];
    try {
      while (true) {
        CommandScope.check();
        int read = input.read(chunk);
        CommandScope.check();
        if (read == -1) break;
        if (spillOut != null) {
          spillOut.write(chunk, 0, read);
        } else if (mem.size() + read <= STREAM_SPILL_THRESHOLD) {
          mem.write(chunk, 0, read);
        } else {
          spillFile = Files.createTempFile("jbox-tail-", ".tmp");
          spillOut = Files.newOutputStream(spillFile, StandardOpenOption.WRITE);
          mem.writeTo(spillOut);
          mem.reset();
          spillOut.write(chunk, 0, read);
        }
      }

      if (spillOut != null) {
        spillOut.close();
        spillOut = null;
        try (SeekableByteChannel ch = Files.newByteChannel(spillFile, StandardOpenOption.READ)) {
          tailSeekable(ch, out, count, false, byteMode);
        }
      } else {
        byte[] data = mem.toByteArray();
        tailInMemory(data, out, count, byteMode);
      }
    } finally {
      if (spillOut != null) {
        try {
          spillOut.close();
        } catch (IOException ignored) {
        }
      }
      if (spillFile != null) {
        try {
          Files.deleteIfExists(spillFile);
        } catch (IOException ignored) {
        }
      }
    }
  }

  private static void tailInMemory(byte[] data, PrintStream out, long count, boolean byteMode) {
    if (data.length == 0 || count <= 0) return;
    if (byteMode) {
      int start = count >= data.length ? 0 : (int) (data.length - count);
      out.write(data, start, data.length - start);
      return;
    }
    long newlines = 0;
    int start = 0;
    for (int i = data.length - 2; i >= 0; i--) {
      if (data[i] == (byte) '\n') {
        newlines++;
        if (newlines == count) {
          start = i + 1;
          break;
        }
      }
    }
    out.write(data, start, data.length - start);
  }

  private static void skipAndCopyBytes(InputStream input, PrintStream out, long skipBytes)
      throws IOException {
    byte[] buf = new byte[CoreutilsIo.CHUNK_BYTES];
    long skipped = 0;
    while (true) {
      CommandScope.check();
      int read = input.read(buf);
      CommandScope.check();
      if (read == -1) return;
      if (skipped >= skipBytes) {
        out.write(buf, 0, read);
      } else if (skipped + read <= skipBytes) {
        skipped += read;
      } else {
        int offset = (int) (skipBytes - skipped);
        skipped = skipBytes;
        out.write(buf, offset, read - offset);
      }
      if (out.checkError()) return;
    }
  }

  private static void skipAndCopyLines(InputStream input, PrintStream out, long skipLines)
      throws IOException {
    byte[] buf = new byte[CoreutilsIo.CHUNK_BYTES];
    long seen = 0;
    while (true) {
      CommandScope.check();
      int read = input.read(buf);
      CommandScope.check();
      if (read == -1) return;
      if (seen >= skipLines) {
        out.write(buf, 0, read);
      } else {
        for (int i = 0; i < read; i++) {
          if (buf[i] == (byte) '\n') {
            seen++;
            if (seen == skipLines) {
              if (i + 1 < read) {
                out.write(buf, i + 1, read - (i + 1));
              }
              break;
            }
          }
        }
      }
      if (out.checkError()) return;
    }
  }

  private static void drainStream(InputStream input) throws IOException {
    byte[] buf = new byte[CoreutilsIo.CHUNK_BYTES];
    while (true) {
      CommandScope.check();
      if (input.read(buf) == -1) return;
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

  private static CountSpec parseSpec(String raw, PrintStream err) {
    try {
      boolean fromStart = raw.startsWith("+");
      String digits = fromStart ? raw.substring(1) : (raw.startsWith("-") ? raw.substring(1) : raw);
      if (digits.isEmpty() || !isDigits(digits)) throw new NumberFormatException();
      return new CountSpec(Long.parseLong(digits), fromStart);
    } catch (NumberFormatException invalid) {
      err.println("tail: invalid count: " + raw);
      err.flush();
      return null;
    }
  }
}

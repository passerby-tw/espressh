package org.espressh.jbox.coreutils;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.espressh.jbox.spi.FsContext;
import org.espressh.jbox.spi.IoContext;

/**
 * Shared Ring 0 / Ring 3 I/O and path helpers for {@code org.espressh.jbox.coreutils}. Contains no
 * mutable static state, never touches JVM global streams or properties, and never closes borrowed
 * standard streams.
 */
final class CoreutilsIo {
  static final int CHUNK_BYTES = 8192;
  static final int CHUNK_CHARS = 8192;

  private CoreutilsIo() {}

  @FunctionalInterface
  interface CharChunkConsumer {
    /** Return {@code false} to stop reading early. */
    boolean accept(char[] buffer, int length) throws IOException;
  }

  @FunctionalInterface
  interface LineConsumer {
    /** Return {@code false} to stop reading early. */
    boolean accept(String line, boolean hadNewline) throws IOException;
  }

  @FunctionalInterface
  interface AppletBody {
    int invoke(PrintStream out, PrintStream err) throws InterruptedException;
  }

  /**
   * Adapts a pure-JDK {@link IoContext} to non-closing UTF-8 {@link PrintStream}s and per-call
   * cooperative cancellation without closing borrowed host streams.
   */
  static int runWithContext(IoContext ctx, AppletBody body) throws InterruptedException {
    Objects.requireNonNull(ctx, "ctx");
    PrintStream out = asPrintStream(ctx.out());
    PrintStream err = asPrintStream(ctx.err());
    try (var scope = CommandScope.enterIfAbsent(ctx::isInterrupted)) {
      try {
        CommandScope.check();
        int code = body.invoke(out, err);
        return CommandScope.current() != null && CommandScope.current().isCancelled() ? 130 : code;
      } catch (CommandScope.Interrupted interrupted) {
        return 130;
      }
    } finally {
      out.flush();
      err.flush();
    }
  }

  private static PrintStream asPrintStream(OutputStream stream) {
    Objects.requireNonNull(stream, "stream");
    if (stream instanceof PrintStream ps) {
      return ps;
    }
    OutputStream nonClosing =
        new FilterOutputStream(stream) {
          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
          }

          @Override
          public void close() throws IOException {
            flush();
          }
        };
    return new PrintStream(nonClosing, false, StandardCharsets.UTF_8);
  }

  static Path resolveOperand(FsContext ctx, String operand) throws IOException {
    Objects.requireNonNull(ctx, "ctx");
    if (operand == null || operand.isEmpty()) {
      throw new NoSuchFileException("");
    }
    if (operand.indexOf('\0') >= 0) {
      throw new IOException("Invalid path containing NUL byte");
    }
    try {
      return ctx.resolve(operand);
    } catch (InvalidPathException invalid) {
      throw new IOException(invalid.getMessage(), invalid);
    }
  }

  /**
   * Resolves {@code operand} against {@code cwd}, rejecting empty strings (which Java {@link
   * Path#resolve(String)} would otherwise map to {@code cwd}) and embedded NUL characters.
   */
  static Path resolveOperand(Path cwd, String operand) throws IOException {
    if (operand == null || operand.isEmpty()) {
      throw new NoSuchFileException("");
    }
    if (operand.indexOf('\0') >= 0) {
      throw new IOException("Invalid path containing NUL byte");
    }
    try {
      return cwd.resolve(operand);
    } catch (InvalidPathException invalid) {
      throw new IOException(invalid.getMessage(), invalid);
    }
  }

  /**
   * Returns {@code true} when {@code rawOperand} refers to {@code .}, {@code ..}, or the filesystem
   * root {@code /}, which destructive commands ({@code rm}, {@code mv}) must refuse.
   */
  static boolean isProtectedDotOrRoot(String rawOperand, Path resolved) {
    String trimmed = rawOperand;
    while (trimmed.length() > 1 && (trimmed.endsWith("/") || trimmed.endsWith("\\"))) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    if (trimmed.equals(".")
        || trimmed.equals("..")
        || trimmed.endsWith("/.")
        || trimmed.endsWith("/..")
        || trimmed.endsWith("\\.")
        || trimmed.endsWith("\\..")) {
      return true;
    }
    Path norm = resolved.toAbsolutePath().normalize();
    return norm.getNameCount() == 0;
  }

  static CharsetDecoder newUtf8Decoder() {
    return StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE);
  }

  /**
   * Streams UTF-8 decoded characters from {@code input} in fixed 8 KB byte chunks, preserving
   * multi-byte sequences split across chunk boundaries and checking {@link CommandScope#check()} on
   * every iteration.
   */
  static void readUtf8Chunks(InputStream input, CharChunkConsumer consumer) throws IOException {
    CharsetDecoder decoder = newUtf8Decoder();
    byte[] raw = new byte[CHUNK_BYTES];
    ByteBuffer byteBuf = ByteBuffer.allocate(CHUNK_BYTES + 8);
    byteBuf.flip();
    char[] chars = new char[CHUNK_CHARS];
    CharBuffer charBuf = CharBuffer.wrap(chars);

    while (true) {
      CommandScope.check();
      byteBuf.compact();
      int maxRead = Math.min(raw.length, byteBuf.remaining());
      int read = input.read(raw, 0, maxRead);
      CommandScope.check();
      boolean eof = read == -1;
      if (!eof && read > 0) {
        byteBuf.put(raw, 0, read);
      }
      byteBuf.flip();

      while (true) {
        charBuf.clear();
        CoderResult result = decoder.decode(byteBuf, charBuf, eof);
        if (charBuf.position() > 0) {
          CommandScope.check();
          if (!consumer.accept(chars, charBuf.position())) {
            return;
          }
        }
        if (result.isOverflow()) {
          continue;
        }
        break;
      }

      if (eof) {
        while (true) {
          charBuf.clear();
          CoderResult flushResult = decoder.flush(charBuf);
          if (charBuf.position() > 0) {
            CommandScope.check();
            if (!consumer.accept(chars, charBuf.position())) {
              return;
            }
          }
          if (flushResult.isOverflow()) {
            continue;
          }
          break;
        }
        return;
      }
    }
  }

  /**
   * Reads UTF-8 lines via chunked decoding while enforcing an explicit {@code maxLineChars} and
   * {@code maxTotalChars} cap so operations that materialize records fail predictably rather than
   * throwing {@link OutOfMemoryError} or silently truncating. Strips {@code \n} and {@code \r\n}
   * line terminators.
   */
  static void readBoundedLines(
      InputStream input, int maxLineChars, long maxTotalChars, LineConsumer consumer)
      throws IOException {
    StringBuilder[] line = {new StringBuilder(256)};
    long[] totalChars = {0L};
    boolean[] pendingCr = {false};
    boolean[] stopped = {false};

    readUtf8Chunks(
        input,
        (buf, len) -> {
          for (int i = 0; i < len; i++) {
            char ch = buf[i];
            if (pendingCr[0]) {
              pendingCr[0] = false;
              if (ch == '\n') {
                String emitted = takeLine(line);
                if (!consumer.accept(emitted, true)) {
                  stopped[0] = true;
                  return false;
                }
                continue;
              }
              appendBounded(line[0], '\r', maxLineChars, totalChars, maxTotalChars);
            }
            if (ch == '\r') {
              pendingCr[0] = true;
              continue;
            }
            if (ch == '\n') {
              String emitted = takeLine(line);
              if (!consumer.accept(emitted, true)) {
                stopped[0] = true;
                return false;
              }
              continue;
            }
            appendBounded(line[0], ch, maxLineChars, totalChars, maxTotalChars);
          }
          return true;
        });

    if (stopped[0]) {
      return;
    }
    if (pendingCr[0]) {
      appendBounded(line[0], '\r', maxLineChars, totalChars, maxTotalChars);
    }
    if (line[0].length() > 0) {
      CommandScope.check();
      String tail = takeLine(line);
      consumer.accept(tail, false);
    }
  }

  private static String takeLine(StringBuilder[] holder) {
    StringBuilder sb = holder[0];
    String emitted = sb.toString();
    if (emitted.length() > 65_536) {
      holder[0] = new StringBuilder(256);
    } else {
      sb.setLength(0);
    }
    return emitted;
  }

  static List<String> collectBoundedLines(InputStream input, int maxLineChars, long maxTotalChars)
      throws IOException {
    List<String> lines = new ArrayList<>();
    readBoundedLines(
        input,
        maxLineChars,
        maxTotalChars,
        (line, hadNewline) -> {
          lines.add(line);
          return true;
        });
    return lines;
  }

  private static void appendBounded(
      StringBuilder line, char ch, int maxLineChars, long[] totalChars, long maxTotalChars)
      throws IOException {
    if (line.length() >= maxLineChars) {
      throw new IOException("line exceeds in-memory limit (" + maxLineChars + " chars)");
    }
    if (totalChars[0] >= maxTotalChars) {
      throw new IOException("input exceeds in-memory limit (" + maxTotalChars + " chars)");
    }
    line.append(ch);
    totalChars[0]++;
  }
}

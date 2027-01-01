package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java NIO {@code wc} utility. Streams input in fixed 8 KB chunks with O(1) heap usage across
 * multi-gigabyte files and arbitrarily long lines without newlines, preserving UTF-8 characters and
 * word transitions across chunk boundaries.
 */
public final class Wc implements Applet<FsContext> {
  public Wc() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  private record Counts(long lines, long words, long chars, long bytes) {
    Counts add(Counts other) {
      return new Counts(
          lines + other.lines, words + other.words, chars + other.chars, bytes + other.bytes);
    }
  }

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    boolean showLines = false;
    boolean showWords = false;
    boolean showBytes = false;
    boolean showChars = false;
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
            case 'l' -> showLines = true;
            case 'w' -> showWords = true;
            case 'c' -> showBytes = true;
            case 'm' -> showChars = true;
            default -> {
              err.println("wc: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (!showLines && !showWords && !showBytes && !showChars) {
      showLines = true;
      showWords = true;
      showBytes = true;
    }

    boolean decodeChars = showWords || showChars;
    int status = 0;
    Counts total = new Counts(0, 0, 0, 0);

    if (operands.isEmpty()) {
      try {
        Counts counts = countStream(CommandScope.input(in), decodeChars);
        printCounts(out, counts, showLines, showWords, showChars, showBytes, null);
      } catch (IOException failure) {
        CommandScope.check();
        err.println("wc: stdin: " + failure.getMessage());
        err.flush();
        status = 1;
      }
    } else {
      for (String operand : operands) {
        CommandScope.check();
        try {
          Counts counts;
          if (operand.equals("-")) {
            counts = countStream(CommandScope.input(in), decodeChars);
          } else {
            Path path = CoreutilsIo.resolveOperand(cwd, operand);
            if (Files.isDirectory(path)) {
              err.println("wc: " + operand + ": Is a directory");
              err.flush();
              status = 1;
              printCounts(
                  out, new Counts(0, 0, 0, 0), showLines, showWords, showChars, showBytes, operand);
              continue;
            }
            try (InputStream fileIn = Files.newInputStream(path)) {
              counts = countStream(fileIn, decodeChars);
            }
          }
          total = total.add(counts);
          printCounts(out, counts, showLines, showWords, showChars, showBytes, operand);
        } catch (IOException failure) {
          CommandScope.check();
          err.println("wc: " + operand + ": " + failure.getMessage());
          err.flush();
          status = 1;
        }
      }
      if (operands.size() > 1) {
        printCounts(out, total, showLines, showWords, showChars, showBytes, "total");
      }
    }

    CommandScope.check();
    out.flush();
    return status;
  }

  private static Counts countStream(InputStream input, boolean decodeChars) throws IOException {
    long lines = 0;
    long words = 0;
    long chars = 0;
    long bytes = 0;

    byte[] raw = new byte[CoreutilsIo.CHUNK_BYTES];
    CharsetDecoder decoder = decodeChars ? CoreutilsIo.newUtf8Decoder() : null;
    ByteBuffer byteBuf = decodeChars ? ByteBuffer.allocate(CoreutilsIo.CHUNK_BYTES + 8) : null;
    if (byteBuf != null) byteBuf.flip();
    char[] charArr = decodeChars ? new char[CoreutilsIo.CHUNK_CHARS] : null;
    CharBuffer charBuf = decodeChars ? CharBuffer.wrap(charArr) : null;

    boolean[] state = {false, false}; // [0] = inWord, [1] = prevHighSurrogate
    long[] wordCharAcc = {0L, 0L}; // [0] = words, [1] = codePoints

    while (true) {
      CommandScope.check();
      int maxRead =
          byteBuf == null
              ? raw.length
              : Math.min(raw.length, byteBuf.capacity() - byteBuf.remaining());
      int read = input.read(raw, 0, maxRead);
      CommandScope.check();
      boolean eof = read == -1;

      if (!eof && read > 0) {
        bytes += read;
        for (int i = 0; i < read; i++) {
          if (raw[i] == (byte) '\n') {
            lines++;
          }
        }
      }

      if (decodeChars) {
        byteBuf.compact();
        if (!eof && read > 0) {
          byteBuf.put(raw, 0, read);
        }
        byteBuf.flip();

        while (true) {
          charBuf.clear();
          CoderResult res = decoder.decode(byteBuf, charBuf, eof);
          if (charBuf.position() > 0) {
            accumulateWordsAndChars(charArr, charBuf.position(), state, wordCharAcc);
          }
          if (res.isOverflow()) continue;
          break;
        }

        if (eof) {
          while (true) {
            charBuf.clear();
            CoderResult flushRes = decoder.flush(charBuf);
            if (charBuf.position() > 0) {
              accumulateWordsAndChars(charArr, charBuf.position(), state, wordCharAcc);
            }
            if (flushRes.isOverflow()) continue;
            break;
          }
        }
      }

      if (eof) {
        words = wordCharAcc[0];
        chars = wordCharAcc[1];
        return new Counts(lines, words, chars, bytes);
      }
    }
  }

  private static void accumulateWordsAndChars(
      char[] buf, int len, boolean[] state, long[] wordCharAcc) {
    boolean inWord = state[0];
    boolean prevHigh = state[1];
    long words = wordCharAcc[0];
    long chars = wordCharAcc[1];

    for (int i = 0; i < len; i++) {
      char ch = buf[i];
      if (prevHigh && Character.isLowSurrogate(ch)) {
        prevHigh = false;
        continue;
      }
      prevHigh = Character.isHighSurrogate(ch);
      chars++;
      if (Character.isWhitespace(ch)) {
        inWord = false;
      } else if (!inWord) {
        inWord = true;
        words++;
      }
    }

    state[0] = inWord;
    state[1] = prevHigh;
    wordCharAcc[0] = words;
    wordCharAcc[1] = chars;
  }

  private static void printCounts(
      PrintStream out,
      Counts counts,
      boolean showLines,
      boolean showWords,
      boolean showChars,
      boolean showBytes,
      String label) {
    StringBuilder sb = new StringBuilder(48);
    if (showLines) appendField(sb, counts.lines());
    if (showWords) appendField(sb, counts.words());
    if (showChars) appendField(sb, counts.chars());
    if (showBytes) appendField(sb, counts.bytes());
    if (label != null) {
      sb.append(' ').append(label);
    }
    out.println(sb);
  }

  private static void appendField(StringBuilder sb, long value) {
    if (sb.length() > 0) sb.append(' ');
    sb.append(value);
  }
}

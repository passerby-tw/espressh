package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure Java NIO {@code cut} utility supporting {@code -b} (bytes), {@code -c} (UTF-8 Unicode code
 * points), and {@code -f} (delimited fields with {@code -d} and {@code -s}).
 *
 * <p>Long-line memory strategy: {@code -b} and {@code -c} stream strictly in O(1) 8 KB chunks with
 * zero line buffering. {@code -f} streams fields directly in O(1) RAM once the first delimiter is
 * observed (or immediately from byte 0 when field 1 is selected without {@code -s}), spilling only
 * an undecided first field exceeding 256 KB to a temporary file deleted on exit.
 */
public final class Cut implements Applet<FsContext> {
  private static final int FIELD1_SPILL_CHARS = 262_144;
  private static final int MODE_NONE = 0;
  private static final int MODE_BYTES = 1;
  private static final int MODE_CHARS = 2;
  private static final int MODE_FIELDS = 3;

  public Cut() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  private record Interval(long start, long end) {}

  private static final class RangeSet {
    private final List<Interval> intervals;

    private RangeSet(List<Interval> intervals) {
      this.intervals = intervals;
    }

    boolean contains(long oneBasedIndex) {
      int lo = 0;
      int hi = intervals.size() - 1;
      while (lo <= hi) {
        int mid = (lo + hi) >>> 1;
        Interval iv = intervals.get(mid);
        if (oneBasedIndex < iv.start()) {
          hi = mid - 1;
        } else if (oneBasedIndex > iv.end()) {
          lo = mid + 1;
        } else {
          return true;
        }
      }
      return false;
    }

    static RangeSet parse(String spec, PrintStream err) {
      if (spec == null || spec.trim().isEmpty()) {
        err.println("cut: invalid byte, character or field list");
        err.flush();
        return null;
      }
      String[] parts = spec.trim().split("[,\\s]+");
      List<Interval> raw = new ArrayList<>(parts.length);
      for (String part : parts) {
        if (part.isEmpty()) {
          err.println("cut: invalid range specification: " + spec);
          err.flush();
          return null;
        }
        int dash = part.indexOf('-');
        try {
          if (dash < 0) {
            long pos = Long.parseLong(part);
            if (pos <= 0) throw new NumberFormatException();
            raw.add(new Interval(pos, pos));
          } else {
            if (part.indexOf('-', dash + 1) >= 0) throw new NumberFormatException();
            String left = part.substring(0, dash);
            String right = part.substring(dash + 1);
            if (left.isEmpty() && right.isEmpty()) throw new NumberFormatException();
            long start = left.isEmpty() ? 1L : Long.parseLong(left);
            long end = right.isEmpty() ? Long.MAX_VALUE : Long.parseLong(right);
            if (start <= 0 || end <= 0 || end < start) throw new NumberFormatException();
            raw.add(new Interval(start, end));
          }
        } catch (NumberFormatException invalid) {
          err.println("cut: invalid range specification: " + part);
          err.flush();
          return null;
        }
      }
      raw.sort(Comparator.comparingLong(Interval::start));
      List<Interval> merged = new ArrayList<>(raw.size());
      for (Interval next : raw) {
        if (merged.isEmpty()) {
          merged.add(next);
        } else {
          Interval prev = merged.get(merged.size() - 1);
          boolean adjacentOrOverlapping =
              prev.end() == Long.MAX_VALUE || next.start() <= prev.end() + 1L;
          if (adjacentOrOverlapping) {
            merged.set(
                merged.size() - 1, new Interval(prev.start(), Math.max(prev.end(), next.end())));
          } else {
            merged.add(next);
          }
        }
      }
      return new RangeSet(merged);
    }
  }

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    int mode = MODE_NONE;
    String listSpec = null;
    Character customDelim = null;
    boolean suppressUndelimited = false;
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
        int pos = 1;
        while (pos < arg.length()) {
          char flag = arg.charAt(pos);
          switch (flag) {
            case 's' -> {
              suppressUndelimited = true;
              pos++;
            }
            case 'b', 'c', 'f' -> {
              if (mode != MODE_NONE) {
                err.println("cut: only one type of list may be specified");
                err.flush();
                return 2;
              }
              mode = (flag == 'b') ? MODE_BYTES : (flag == 'c') ? MODE_CHARS : MODE_FIELDS;
              if (pos + 1 < arg.length()) {
                listSpec = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                listSpec = args[++i];
                pos = arg.length();
              } else {
                err.println("cut: option requires an argument: -" + flag);
                err.flush();
                return 2;
              }
            }
            case 'd' -> {
              String d;
              if (pos + 1 < arg.length()) {
                d = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                d = args[++i];
                pos = arg.length();
              } else {
                err.println("cut: option requires an argument: -d");
                err.flush();
                return 2;
              }
              if (d.length() != 1) {
                err.println("cut: the delimiter must be a single character");
                err.flush();
                return 2;
              }
              customDelim = d.charAt(0);
            }
            default -> {
              err.println("cut: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (mode == MODE_NONE) {
      err.println("cut: you must specify a list of bytes, characters, or fields");
      err.flush();
      return 2;
    }
    if (mode != MODE_FIELDS && (customDelim != null || suppressUndelimited)) {
      err.println("cut: an input delimiter or -s may be specified only when operating on fields");
      err.flush();
      return 2;
    }

    RangeSet ranges = RangeSet.parse(listSpec, err);
    if (ranges == null) return 2;
    char delim = customDelim != null ? customDelim.charValue() : '\t';

    if (operands.isEmpty()) {
      operands.add("-");
    }

    int status = 0;
    for (String operand : operands) {
      CommandScope.check();
      try {
        if (operand.equals("-")) {
          processStream(CommandScope.input(in), out, mode, ranges, delim, suppressUndelimited);
        } else {
          Path path = CoreutilsIo.resolveOperand(cwd, operand);
          if (Files.isDirectory(path)) {
            err.println("cut: " + operand + ": Is a directory");
            err.flush();
            status = 1;
            continue;
          }
          try (InputStream fileIn = Files.newInputStream(path)) {
            processStream(fileIn, out, mode, ranges, delim, suppressUndelimited);
          }
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("cut: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    CommandScope.check();
    out.flush();
    return status;
  }

  private static void processStream(
      InputStream input,
      PrintStream out,
      int mode,
      RangeSet ranges,
      char delim,
      boolean suppressUndelimited)
      throws IOException {
    switch (mode) {
      case MODE_BYTES -> cutBytes(input, out, ranges);
      case MODE_CHARS -> cutChars(input, out, ranges);
      case MODE_FIELDS -> cutFields(input, out, ranges, delim, suppressUndelimited);
      default -> throw new IllegalStateException();
    }
  }

  private static void cutBytes(InputStream input, PrintStream out, RangeSet ranges)
      throws IOException {
    byte[] inBuf = new byte[CoreutilsIo.CHUNK_BYTES];
    byte[] outBuf = new byte[CoreutilsIo.CHUNK_BYTES];
    int outPos = 0;
    long lineBytePos = 0L;

    while (true) {
      CommandScope.check();
      int read = input.read(inBuf);
      CommandScope.check();
      if (read == -1) break;
      for (int i = 0; i < read; i++) {
        byte b = inBuf[i];
        if (b == (byte) '\n') {
          outBuf[outPos++] = (byte) '\n';
          lineBytePos = 0L;
        } else {
          lineBytePos++;
          if (ranges.contains(lineBytePos)) {
            outBuf[outPos++] = b;
          }
        }
        if (outPos == outBuf.length) {
          out.write(outBuf, 0, outPos);
          outPos = 0;
          if (out.checkError()) return;
        }
      }
    }
    if (lineBytePos > 0) {
      outBuf[outPos++] = (byte) '\n';
    }
    if (outPos > 0) {
      out.write(outBuf, 0, outPos);
    }
  }

  private static void cutChars(InputStream input, PrintStream out, RangeSet ranges)
      throws IOException {
    StringBuilder outChunk = new StringBuilder(1024);
    long[] charIndex = {0L};
    boolean[] prevHigh = {false};
    boolean[] includeSurrogateLow = {false};

    CoreutilsIo.readUtf8Chunks(
        input,
        (buf, len) -> {
          outChunk.setLength(0);
          for (int i = 0; i < len; i++) {
            char ch = buf[i];
            if (prevHigh[0] && Character.isLowSurrogate(ch)) {
              prevHigh[0] = false;
              if (includeSurrogateLow[0]) {
                outChunk.append(ch);
              }
              continue;
            }
            prevHigh[0] = false;
            includeSurrogateLow[0] = false;

            if (ch == '\n') {
              outChunk.append('\n');
              charIndex[0] = 0L;
            } else {
              charIndex[0]++;
              boolean selected = ranges.contains(charIndex[0]);
              if (Character.isHighSurrogate(ch)) {
                prevHigh[0] = true;
                includeSurrogateLow[0] = selected;
              }
              if (selected) {
                outChunk.append(ch);
              }
            }
          }
          if (outChunk.length() > 0) {
            out.print(outChunk);
          }
          return !out.checkError();
        });

    if (charIndex[0] > 0) {
      out.print('\n');
    }
  }

  private static void cutFields(
      InputStream input,
      PrintStream out,
      RangeSet ranges,
      char delim,
      boolean suppressUndelimited)
      throws IOException {
    boolean selectField1 = ranges.contains(1L);
    // Field 1 needs buffering only when its fate depends on whether a delimiter eventually appears:
    //  - (!selectField1 && !suppressUndelimited): print whole line if NO delimiter, drop if delimited
    //  - (selectField1 && suppressUndelimited): drop if NO delimiter, print field 1 if delimited
    boolean bufferField1 = (selectField1 == suppressUndelimited);
    boolean directStreamField1 = selectField1 && !suppressUndelimited;

    StringBuilder field1Mem = new StringBuilder(256);
    Path[] spillPath = {null};
    OutputStream[] spillOut = {null};
    long[] fieldIndex = {1L};
    boolean[] seenAnyCharInLine = {false};
    boolean[] seenDelim = {false};
    boolean[] printedAnyField = {false};

    try {
      CoreutilsIo.readUtf8Chunks(
          input,
          (buf, len) -> {
            for (int i = 0; i < len; i++) {
              char ch = buf[i];
              if (ch == '\n') {
                finishFieldLine(
                    out,
                    selectField1,
                    suppressUndelimited,
                    bufferField1,
                    field1Mem,
                    spillPath,
                    spillOut,
                    seenAnyCharInLine[0],
                    seenDelim[0]);
                fieldIndex[0] = 1L;
                seenAnyCharInLine[0] = false;
                seenDelim[0] = false;
                printedAnyField[0] = false;
                if (out.checkError()) return false;
                continue;
              }

              seenAnyCharInLine[0] = true;
              if (ch == delim) {
                if (!seenDelim[0]) {
                  seenDelim[0] = true;
                  if (selectField1) {
                    if (bufferField1) {
                      flushBufferedField1(out, field1Mem, spillPath[0], spillOut);
                    }
                    printedAnyField[0] = true;
                  } else if (bufferField1) {
                    discardBufferedField1(field1Mem, spillPath[0], spillOut);
                  }
                }
                fieldIndex[0]++;
                if (ranges.contains(fieldIndex[0])) {
                  if (printedAnyField[0]) {
                    out.print(delim);
                  }
                  printedAnyField[0] = true;
                }
              } else if (!seenDelim[0]) {
                if (directStreamField1) {
                  out.print(ch);
                  printedAnyField[0] = true;
                } else if (bufferField1) {
                  appendField1Char(ch, field1Mem, spillPath, spillOut);
                }
              } else if (ranges.contains(fieldIndex[0])) {
                out.print(ch);
              }
            }
            return !out.checkError();
          });

      if (seenAnyCharInLine[0]) {
        finishFieldLine(
            out,
            selectField1,
            suppressUndelimited,
            bufferField1,
            field1Mem,
            spillPath,
            spillOut,
            true,
            seenDelim[0]);
      }
    } finally {
      if (spillOut[0] != null) {
        try {
          spillOut[0].close();
        } catch (IOException ignored) {
        }
      }
      if (spillPath[0] != null) {
        try {
          Files.deleteIfExists(spillPath[0]);
        } catch (IOException ignored) {
        }
      }
    }
  }

  private static void appendField1Char(
      char ch, StringBuilder mem, Path[] spillPath, OutputStream[] spillOut) throws IOException {
    if (spillOut[0] == null && mem.length() < FIELD1_SPILL_CHARS) {
      mem.append(ch);
      return;
    }
    if (spillOut[0] == null) {
      if (spillPath[0] == null) {
        spillPath[0] = Files.createTempFile("jbox-cut-", ".tmp");
      }
      spillOut[0] =
          Files.newOutputStream(
              spillPath[0],
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE);
      spillOut[0].write(mem.toString().getBytes(StandardCharsets.UTF_8));
      mem.setLength(0);
    }
    spillOut[0].write(String.valueOf(ch).getBytes(StandardCharsets.UTF_8));
  }

  private static void flushBufferedField1(
      PrintStream out, StringBuilder mem, Path spillPath, OutputStream[] spillOut)
      throws IOException {
    if (spillOut[0] != null) {
      spillOut[0].close();
      spillOut[0] = null;
      byte[] buf = new byte[CoreutilsIo.CHUNK_BYTES];
      try (InputStream in = Files.newInputStream(spillPath)) {
        while (true) {
          CommandScope.check();
          int r = in.read(buf);
          CommandScope.check();
          if (r == -1) break;
          out.write(buf, 0, r);
        }
      }
      Files.newOutputStream(spillPath, StandardOpenOption.TRUNCATE_EXISTING).close();
    } else if (mem.length() > 0) {
      out.print(mem);
      mem.setLength(0);
    }
  }

  private static void discardBufferedField1(
      StringBuilder mem, Path spillPath, OutputStream[] spillOut) throws IOException {
    mem.setLength(0);
    if (spillOut[0] != null) {
      spillOut[0].close();
      spillOut[0] = null;
      Files.newOutputStream(spillPath, StandardOpenOption.TRUNCATE_EXISTING).close();
    }
  }

  private static void finishFieldLine(
      PrintStream out,
      boolean selectField1,
      boolean suppressUndelimited,
      boolean bufferField1,
      StringBuilder field1Mem,
      Path[] spillPath,
      OutputStream[] spillOut,
      boolean seenAnyCharInLine,
      boolean seenDelim)
      throws IOException {
    if (!seenDelim) {
      if (suppressUndelimited) {
        if (bufferField1) {
          discardBufferedField1(field1Mem, spillPath[0], spillOut);
        }
        return; // Completely suppress undelimited line (including newline).
      }
      // POSIX cut without -s outputs the entire undelimited line untouched.
      if (bufferField1) {
        flushBufferedField1(out, field1Mem, spillPath[0], spillOut);
      }
      out.print('\n');
      return;
    }
    out.print('\n');
  }
}

package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;

/**
 * Pure Java NIO {@code sort} utility with per-record memory accounting, chunked zero-copy UTF-8 run
 * serialization, and memory-adaptive external merge-sort (§4.3 & §6.3).
 *
 * <p>Memory strategy:
 *
 * <ul>
 *   <li>Each buffered record charges both a fixed per-record object/slot overhead ({@value
 *       #RECORD_OVERHEAD_BYTES} bytes, preventing empty-line {@link ArrayList} OOMs) and its UTF-16
 *       character budget ({@code 2 * line.length()} bytes).
 *   <li>Each in-memory run is bounded to at most {@value #MAX_RUN_RECORDS} records and {@value
 *       #MAX_RUN_BYTES} accounted bytes (~12 MiB).
 *   <li>External merge fan-in adapts dynamically between {@code 2} and {@value
 *       #MAX_OPEN_MERGE_RUNS} runs based on each run's recorded maximum line length so merging
 *       multi-megabyte lines stays well within a {@code -Xmx64m} heap while short/empty lines still
 *       merge 32-way.
 * </ul>
 */
public final class Sort implements Applet<FsContext> {
  static final int MAX_LINE_CHARS = 8 * 1024 * 1024;
  static final int MAX_RUN_RECORDS = 200_000;
  static final long MAX_RUN_BYTES = 12L * 1024 * 1024;
  static final long MERGE_BUDGET_BYTES = 14L * 1024 * 1024;
  static final long RECORD_OVERHEAD_BYTES = 64L;
  static final int MAX_OPEN_MERGE_RUNS = 32;
  static final int MAX_TOTAL_RUNS = 512;

  public Sort() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  private record RunMeta(Path file, int maxLineChars) {}

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    boolean reverse = false;
    boolean numeric = false;
    boolean unique = false;
    boolean ignoreCase = false;
    Character fieldSep = null;
    int keyField = 0;
    String outputPath = null;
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
            case 'r' -> {
              reverse = true;
              pos++;
            }
            case 'n' -> {
              numeric = true;
              pos++;
            }
            case 'u' -> {
              unique = true;
              pos++;
            }
            case 'f' -> {
              ignoreCase = true;
              pos++;
            }
            case 't' -> {
              String sep;
              if (pos + 1 < arg.length()) {
                sep = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                sep = args[++i];
                pos = arg.length();
              } else {
                err.println("sort: option requires an argument: -t");
                err.flush();
                return 2;
              }
              if (sep.length() != 1) {
                err.println("sort: field separator must be a single character: " + sep);
                err.flush();
                return 2;
              }
              fieldSep = sep.charAt(0);
            }
            case 'k' -> {
              String spec;
              if (pos + 1 < arg.length()) {
                spec = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                spec = args[++i];
                pos = arg.length();
              } else {
                err.println("sort: option requires an argument: -k");
                err.flush();
                return 2;
              }
              int parsedKey = parseKeySpec(spec, err);
              if (parsedKey <= 0) return 2;
              keyField = parsedKey;
            }
            case 'o' -> {
              if (pos + 1 < arg.length()) {
                outputPath = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                outputPath = args[++i];
                pos = arg.length();
              } else {
                err.println("sort: option requires an argument: -o");
                err.flush();
                return 2;
              }
            }
            default -> {
              err.println("sort: unsupported option: -" + flag);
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

    final boolean num = numeric;
    final boolean fold = ignoreCase;
    final Character sep = fieldSep;
    final int field = keyField;

    Comparator<String> keyComparator =
        (a, b) -> {
          CommandScope.check();
          String ka = field > 0 ? extractField(a, field, sep) : a;
          String kb = field > 0 ? extractField(b, field, sep) : b;
          if (num) {
            return compareNumeric(ka, kb);
          }
          if (fold) {
            return ka.toUpperCase(Locale.ROOT).compareTo(kb.toUpperCase(Locale.ROOT));
          }
          return ka.compareTo(kb);
        };

    Comparator<String> fullComparator =
        unique
            ? keyComparator
            : keyComparator.thenComparing(
                fold
                    ? (a, b) -> a.toUpperCase(Locale.ROOT).compareTo(b.toUpperCase(Locale.ROOT))
                    : Comparator.naturalOrder());
    if (reverse) {
      fullComparator = fullComparator.reversed();
    }
    Comparator<String> dedupComparator = reverse ? keyComparator.reversed() : keyComparator;

    List<RunMeta> runs = new ArrayList<>();
    List<String> buffer = new ArrayList<>(1024);
    long[] runBytes = {0L};
    int[] runMaxChars = {0};
    int[] totalRunsCreated = {0};
    final Comparator<String> runSortOrder = fullComparator;
    final boolean uniqFlag = unique;

    try {
      for (String operand : operands) {
        CommandScope.check();
        try {
          if (operand.equals("-")) {
            appendLines(
                CommandScope.input(in),
                buffer,
                runBytes,
                runMaxChars,
                totalRunsCreated,
                runs,
                runSortOrder,
                uniqFlag,
                dedupComparator);
          } else {
            Path path = CoreutilsIo.resolveOperand(cwd, operand);
            if (Files.isDirectory(path)) {
              err.println("sort: " + operand + ": Is a directory");
              err.flush();
              return 1;
            }
            try (InputStream fileIn = Files.newInputStream(path)) {
              appendLines(
                  fileIn,
                  buffer,
                  runBytes,
                  runMaxChars,
                  totalRunsCreated,
                  runs,
                  runSortOrder,
                  uniqFlag,
                  dedupComparator);
            }
          }
        } catch (IOException failure) {
          CommandScope.check();
          err.println("sort: " + operand + ": " + failure.getMessage());
          err.flush();
          return 1;
        }
      }

      CommandScope.check();

      if (runs.isEmpty()) {
        // Fast in-memory path: entire input fit within a single bounded run.
        buffer.sort(fullComparator);
        CommandScope.check();
        try {
          if (outputPath != null) {
            Path target = CoreutilsIo.resolveOperand(cwd, outputPath);
            try (OutputStream rawOut =
                    Files.newOutputStream(
                        target,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE);
                BufferedOutputStream bos = new BufferedOutputStream(rawOut, CoreutilsIo.CHUNK_BYTES);
                PrintStream fileOut = new PrintStream(bos, false, StandardCharsets.UTF_8)) {
              writeSorted(buffer, unique, dedupComparator, fileOut);
              fileOut.flush();
            }
          } else {
            writeSorted(buffer, unique, dedupComparator, out);
            out.flush();
          }
        } catch (IOException failure) {
          CommandScope.check();
          err.println("sort: " + (outputPath != null ? outputPath : "stdout") + ": " + failure.getMessage());
          err.flush();
          return 1;
        }
        return 0;
      }

      // External merge path: spill final partial buffer, release ArrayList, and merge runs with
      // memory-adaptive fan-in.
      try {
        if (!buffer.isEmpty()) {
          spillSortedRun(
              buffer,
              runMaxChars[0],
              totalRunsCreated,
              runs,
              fullComparator,
              unique,
              dedupComparator);
          buffer.clear();
        }
        buffer = null;
        runBytes[0] = 0L;
        runMaxChars[0] = 0;

        while (true) {
          int batchCount = selectMergeBatchCount(runs, unique);
          if (runs.size() <= batchCount) {
            break;
          }
          CommandScope.check();
          List<RunMeta> batch = new ArrayList<>(runs.subList(0, batchCount));
          RunMeta merged = mergeBatchToTempFile(batch, fullComparator, unique, dedupComparator);
          for (RunMeta consumed : batch) {
            Files.deleteIfExists(consumed.file());
          }
          runs.subList(0, batchCount).clear();
          runs.add(merged);
        }

        if (outputPath != null) {
          Path target = CoreutilsIo.resolveOperand(cwd, outputPath);
          try (OutputStream rawOut =
                  Files.newOutputStream(
                      target,
                      StandardOpenOption.CREATE,
                      StandardOpenOption.TRUNCATE_EXISTING,
                      StandardOpenOption.WRITE);
              BufferedOutputStream bos = new BufferedOutputStream(rawOut, CoreutilsIo.CHUNK_BYTES);
              PrintStream fileOut = new PrintStream(bos, false, StandardCharsets.UTF_8)) {
            mergeRunsToPrintStream(runs, fullComparator, unique, dedupComparator, fileOut);
            fileOut.flush();
          }
        } else {
          mergeRunsToPrintStream(runs, fullComparator, unique, dedupComparator, out);
          out.flush();
        }
      } catch (IOException failure) {
        CommandScope.check();
        String label = outputPath != null ? outputPath : "merge";
        err.println("sort: " + label + ": " + failure.getMessage());
        err.flush();
        return 1;
      }
      return 0;
    } finally {
      for (RunMeta runMeta : runs) {
        try {
          Files.deleteIfExists(runMeta.file());
        } catch (IOException ignored) {
        }
      }
    }
  }

  /**
   * Selects a merge fan-in between {@code 2} and {@link #MAX_OPEN_MERGE_RUNS} so the live head
   * strings of open {@link RunCursor}s plus transient decode buffer fit within {@link
   * #MERGE_BUDGET_BYTES}.
   */
  static int selectMergeBatchCount(List<RunMeta> runs, boolean unique) {
    if (runs.size() <= 2) {
      return runs.size();
    }
    int limit = Math.min(runs.size(), MAX_OPEN_MERGE_RUNS);
    long liveCursorsBytes = 0L;
    int maxCharsInBatch = 0;
    int count = 0;
    for (int i = 0; i < limit; i++) {
      int runMax = runs.get(i).maxLineChars();
      int nextMax = Math.max(maxCharsInBatch, runMax);
      long cursorBytes = RECORD_OVERHEAD_BYTES + 4096L + (long) runMax * 2L;
      // Account for one transient byte[] allocation inside RunCursor.advance() and optional prev
      // retention for -u.
      long transientAndPrev = (long) nextMax * (unique ? 4L : 2L);
      if (count >= 2 && liveCursorsBytes + cursorBytes + transientAndPrev > MERGE_BUDGET_BYTES) {
        break;
      }
      liveCursorsBytes += cursorBytes;
      maxCharsInBatch = nextMax;
      count++;
    }
    return Math.max(2, count);
  }

  private static void appendLines(
      InputStream input,
      List<String> buffer,
      long[] runBytes,
      int[] runMaxChars,
      int[] totalRunsCreated,
      List<RunMeta> runs,
      Comparator<String> fullComparator,
      boolean unique,
      Comparator<String> dedupComparator)
      throws IOException {
    CoreutilsIo.readBoundedLines(
        input,
        MAX_LINE_CHARS,
        Long.MAX_VALUE,
        (line, hadNewline) -> {
          long cost = RECORD_OVERHEAD_BYTES + (long) line.length() * 2L;
          if (!buffer.isEmpty()
              && (buffer.size() >= MAX_RUN_RECORDS || runBytes[0] + cost > MAX_RUN_BYTES)) {
            spillSortedRun(
                buffer,
                runMaxChars[0],
                totalRunsCreated,
                runs,
                fullComparator,
                unique,
                dedupComparator);
            buffer.clear();
            runBytes[0] = 0L;
            runMaxChars[0] = 0;
          }
          buffer.add(line);
          runBytes[0] += cost;
          if (line.length() > runMaxChars[0]) {
            runMaxChars[0] = line.length();
          }
          return true;
        });
  }

  private static void spillSortedRun(
      List<String> buffer,
      int maxLineChars,
      int[] totalRunsCreated,
      List<RunMeta> runs,
      Comparator<String> fullComparator,
      boolean unique,
      Comparator<String> dedupComparator)
      throws IOException {
    if (totalRunsCreated[0] >= MAX_TOTAL_RUNS) {
      throw new IOException("input exceeds maximum external sort runs (" + MAX_TOTAL_RUNS + ")");
    }
    CommandScope.check();
    buffer.sort(fullComparator);
    CommandScope.check();
    Path runFile = Files.createTempFile("jbox-sort-run-", ".tmp");
    totalRunsCreated[0]++;
    runs.add(new RunMeta(runFile, maxLineChars));

    byte[] encodeScratch = new byte[CoreutilsIo.CHUNK_BYTES];
    try (OutputStream raw =
            Files.newOutputStream(
                runFile, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        BufferedOutputStream bos = new BufferedOutputStream(raw, CoreutilsIo.CHUNK_BYTES);
        DataOutputStream dos = new DataOutputStream(bos)) {
      String prev = null;
      for (int i = 0; i < buffer.size(); i++) {
        CommandScope.check();
        // Release slot immediately so heap shrinks monotonically while spilling large lines.
        String line = buffer.set(i, null);
        if (unique && prev != null && dedupComparator.compare(prev, line) == 0) {
          continue;
        }
        writeLengthPrefixedUtf8(dos, line, encodeScratch);
        if (unique) {
          prev = line;
        }
      }
      dos.writeInt(-1);
      dos.flush();
    }
  }

  private static RunMeta mergeBatchToTempFile(
      List<RunMeta> batch,
      Comparator<String> fullComparator,
      boolean unique,
      Comparator<String> dedupComparator)
      throws IOException {
    Path outRun = Files.createTempFile("jbox-sort-merge-", ".tmp");
    boolean ok = false;
    int mergedMaxChars = 0;
    for (RunMeta m : batch) {
      if (m.maxLineChars() > mergedMaxChars) {
        mergedMaxChars = m.maxLineChars();
      }
    }
    List<RunCursor> cursors = new ArrayList<>(batch.size());
    byte[] encodeScratch = new byte[CoreutilsIo.CHUNK_BYTES];
    try {
      PriorityQueue<RunCursor> pq = openRunQueue(batch, cursors, fullComparator);
      try (OutputStream raw =
              Files.newOutputStream(
                  outRun, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
          BufferedOutputStream bos = new BufferedOutputStream(raw, CoreutilsIo.CHUNK_BYTES);
          DataOutputStream dos = new DataOutputStream(bos)) {
        String prev = null;
        while (!pq.isEmpty()) {
          CommandScope.check();
          RunCursor top = pq.poll();
          String line = top.current;
          top.current = null;
          if (!unique || prev == null || dedupComparator.compare(prev, line) != 0) {
            writeLengthPrefixedUtf8(dos, line, encodeScratch);
            if (unique) {
              prev = line;
            }
          }
          line = null;
          if (top.advance()) {
            pq.add(top);
          }
        }
        dos.writeInt(-1);
        dos.flush();
      }
      ok = true;
      return new RunMeta(outRun, mergedMaxChars);
    } finally {
      closeAllCursors(cursors);
      if (!ok) {
        try {
          Files.deleteIfExists(outRun);
        } catch (IOException ignored) {
        }
      }
    }
  }

  private static void mergeRunsToPrintStream(
      List<RunMeta> batch,
      Comparator<String> fullComparator,
      boolean unique,
      Comparator<String> dedupComparator,
      PrintStream out)
      throws IOException {
    List<RunCursor> cursors = new ArrayList<>(batch.size());
    byte[] outBuf = new byte[CoreutilsIo.CHUNK_BYTES];
    int[] outPos = {0};
    try {
      PriorityQueue<RunCursor> pq = openRunQueue(batch, cursors, fullComparator);
      String prev = null;
      while (!pq.isEmpty()) {
        CommandScope.check();
        RunCursor top = pq.poll();
        String line = top.current;
        top.current = null;
        if (!unique || prev == null || dedupComparator.compare(prev, line) != 0) {
          writeUtf8LineToStream(out, line, outBuf, outPos);
          if (out.checkError()) return;
          if (unique) {
            prev = line;
          }
        }
        line = null;
        if (top.advance()) {
          pq.add(top);
        }
      }
      if (outPos[0] > 0) {
        out.write(outBuf, 0, outPos[0]);
        outPos[0] = 0;
      }
    } finally {
      closeAllCursors(cursors);
    }
  }

  private static PriorityQueue<RunCursor> openRunQueue(
      List<RunMeta> metas, List<RunCursor> cursors, Comparator<String> fullComparator)
      throws IOException {
    PriorityQueue<RunCursor> pq =
        new PriorityQueue<>(
            Math.max(1, metas.size()),
            (a, b) -> {
              int c = fullComparator.compare(a.current, b.current);
              return c != 0 ? c : Integer.compare(a.runOrder, b.runOrder);
            });
    for (int i = 0; i < metas.size(); i++) {
      RunCursor cursor = new RunCursor(metas.get(i).file(), i);
      cursors.add(cursor);
      if (cursor.advance()) {
        pq.add(cursor);
      }
    }
    return pq;
  }

  private static void closeAllCursors(List<RunCursor> cursors) {
    for (RunCursor cursor : cursors) {
      try {
        cursor.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static final class RunCursor implements AutoCloseable {
    private final DataInputStream dis;
    final int runOrder;
    String current;

    RunCursor(Path file, int runOrder) throws IOException {
      this.dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 4096));
      this.runOrder = runOrder;
    }

    boolean advance() throws IOException {
      CommandScope.check();
      int len = dis.readInt();
      if (len < 0) {
        current = null;
        return false;
      }
      if (len == 0) {
        current = "";
        return true;
      }
      byte[] bytes = new byte[len];
      dis.readFully(bytes);
      current = new String(bytes, StandardCharsets.UTF_8);
      return true;
    }

    @Override
    public void close() throws IOException {
      dis.close();
    }
  }

  private static void writeSorted(
      List<String> lines, boolean unique, Comparator<String> dedupComparator, PrintStream out)
      throws IOException {
    byte[] outBuf = new byte[CoreutilsIo.CHUNK_BYTES];
    int[] outPos = {0};
    String prev = null;
    for (String line : lines) {
      CommandScope.check();
      if (unique && prev != null && dedupComparator.compare(prev, line) == 0) {
        continue;
      }
      writeUtf8LineToStream(out, line, outBuf, outPos);
      if (out.checkError()) return;
      if (unique) {
        prev = line;
      }
    }
    if (outPos[0] > 0) {
      out.write(outBuf, 0, outPos[0]);
      outPos[0] = 0;
    }
  }

  private static int utf8EncodedLength(String s) {
    int n = s.length();
    long bytes = 0L;
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      if (c <= 0x7F) {
        bytes += 1L;
      } else if (c <= 0x7FF) {
        bytes += 2L;
      } else if (Character.isHighSurrogate(c)
          && i + 1 < n
          && Character.isLowSurrogate(s.charAt(i + 1))) {
        bytes += 4L;
        i++;
      } else if (Character.isSurrogate(c)) {
        bytes += 1L; // '?' replacement matching StandardCharsets.UTF_8
      } else {
        bytes += 3L;
      }
    }
    if (bytes > Integer.MAX_VALUE) {
      throw new IllegalStateException("UTF-8 line exceeds 2 GiB");
    }
    return (int) bytes;
  }

  private static void writeLengthPrefixedUtf8(
      DataOutputStream dos, String line, byte[] scratch) throws IOException {
    int byteLen = utf8EncodedLength(line);
    dos.writeInt(byteLen);
    if (byteLen == 0) return;
    int pos = 0;
    int n = line.length();
    for (int i = 0; i < n; i++) {
      if (pos > scratch.length - 4) {
        dos.write(scratch, 0, pos);
        pos = 0;
      }
      char c = line.charAt(i);
      if (c <= 0x7F) {
        scratch[pos++] = (byte) c;
      } else if (c <= 0x7FF) {
        scratch[pos++] = (byte) (0xC0 | (c >> 6));
        scratch[pos++] = (byte) (0x80 | (c & 0x3F));
      } else if (Character.isHighSurrogate(c)
          && i + 1 < n
          && Character.isLowSurrogate(line.charAt(i + 1))) {
        int cp = Character.toCodePoint(c, line.charAt(++i));
        scratch[pos++] = (byte) (0xF0 | (cp >> 18));
        scratch[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
        scratch[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
        scratch[pos++] = (byte) (0x80 | (cp & 0x3F));
      } else if (Character.isSurrogate(c)) {
        scratch[pos++] = (byte) '?';
      } else {
        scratch[pos++] = (byte) (0xE0 | (c >> 12));
        scratch[pos++] = (byte) (0x80 | ((c >> 6) & 0x3F));
        scratch[pos++] = (byte) (0x80 | (c & 0x3F));
      }
    }
    if (pos > 0) {
      dos.write(scratch, 0, pos);
    }
  }

  private static void writeUtf8LineToStream(
      OutputStream out, String line, byte[] scratch, int[] posRef) throws IOException {
    int pos = posRef[0];
    int n = line.length();
    for (int i = 0; i < n; i++) {
      if (pos > scratch.length - 5) {
        out.write(scratch, 0, pos);
        pos = 0;
      }
      char c = line.charAt(i);
      if (c <= 0x7F) {
        scratch[pos++] = (byte) c;
      } else if (c <= 0x7FF) {
        scratch[pos++] = (byte) (0xC0 | (c >> 6));
        scratch[pos++] = (byte) (0x80 | (c & 0x3F));
      } else if (Character.isHighSurrogate(c)
          && i + 1 < n
          && Character.isLowSurrogate(line.charAt(i + 1))) {
        int cp = Character.toCodePoint(c, line.charAt(++i));
        scratch[pos++] = (byte) (0xF0 | (cp >> 18));
        scratch[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
        scratch[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
        scratch[pos++] = (byte) (0x80 | (cp & 0x3F));
      } else if (Character.isSurrogate(c)) {
        scratch[pos++] = (byte) '?';
      } else {
        scratch[pos++] = (byte) (0xE0 | (c >> 12));
        scratch[pos++] = (byte) (0x80 | ((c >> 6) & 0x3F));
        scratch[pos++] = (byte) (0x80 | (c & 0x3F));
      }
    }
    if (pos >= scratch.length) {
      out.write(scratch, 0, pos);
      pos = 0;
    }
    scratch[pos++] = (byte) '\n';
    posRef[0] = pos;
  }

  private static int parseKeySpec(String spec, PrintStream err) {
    int comma = spec.indexOf(',');
    String first = comma >= 0 ? spec.substring(0, comma) : spec;
    int dot = first.indexOf('.');
    if (dot >= 0) first = first.substring(0, dot);
    try {
      int k = Integer.parseInt(first);
      if (k <= 0) throw new NumberFormatException();
      return k;
    } catch (NumberFormatException invalid) {
      err.println("sort: invalid key specification: " + spec);
      err.flush();
      return -1;
    }
  }

  private static String extractField(String line, int oneBasedField, Character sep) {
    if (sep != null) {
      char d = sep.charValue();
      int currentField = 1;
      int start = 0;
      for (int i = 0; i < line.length(); i++) {
        if (line.charAt(i) == d) {
          if (currentField == oneBasedField) {
            return line.substring(start, i);
          }
          currentField++;
          start = i + 1;
        }
      }
      return currentField == oneBasedField ? line.substring(start) : "";
    }

    int len = line.length();
    int idx = 0;
    for (int f = 1; f <= oneBasedField; f++) {
      while (idx < len && Character.isWhitespace(line.charAt(idx))) idx++;
      if (idx >= len) return "";
      int start = idx;
      while (idx < len && !Character.isWhitespace(line.charAt(idx))) idx++;
      if (f == oneBasedField) {
        return line.substring(start, idx);
      }
    }
    return "";
  }

  private static int compareNumeric(String a, String b) {
    BigDecimal na = parseLeadingDecimal(a);
    BigDecimal nb = parseLeadingDecimal(b);
    return na.compareTo(nb);
  }

  private static BigDecimal parseLeadingDecimal(String s) {
    int len = s.length();
    int i = 0;
    while (i < len && Character.isWhitespace(s.charAt(i))) i++;
    int start = i;
    if (i < len && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
    int digits = 0;
    while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
      i++;
      digits++;
    }
    if (i < len && s.charAt(i) == '.') {
      i++;
      while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
        i++;
        digits++;
      }
    }
    if (digits == 0) return BigDecimal.ZERO;
    try {
      return new BigDecimal(s.substring(start, i));
    } catch (NumberFormatException fallback) {
      return BigDecimal.ZERO;
    }
  }
}

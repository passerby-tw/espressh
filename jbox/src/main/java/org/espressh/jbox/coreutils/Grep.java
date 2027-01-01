package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Pure Java NIO {@code grep} utility with chunked UTF-8 decoding and bounded heap usage (§4.3 &
 * §7.2).
 *
 * <p>Long-line memory strategy:
 *
 * <ul>
 *   <li>Lines up to 262,144 UTF-16 chars (~512 KB) are matched directly in a reusable in-memory
 *       buffer with zero temporary files.
 *   <li>Lines exceeding 262,144 chars (including >64 MB single lines and multi-gigabyte inputs with
 *       no newlines):
 *       <ul>
 *         <li>For fixed-string ({@code -F}) or metacharacter-free literal patterns, matching runs
 *             via an O(1) sliding window across 8 KB chunks; once matched in normal output mode,
 *             remaining chunks stream directly to {@code stdout}, while undecided bytes spill to a
 *             private temporary file truncated after each line and deleted on exit.
 *         <li>For general regular expressions, oversized lines spill UTF-16 code units to a private
 *             temporary {@link SeekableByteChannel} exposed to {@link Pattern#matcher} as a 64 KB
 *             paged {@link CharSequence}, keeping heap usage bounded without silent truncation.
 *       </ul>
 * </ul>
 */
public final class Grep implements Applet<FsContext> {
  static final int IN_MEMORY_LINE_CHARS = 262_144;

  public Grep() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  private static final class Options {
    boolean fixedStrings;
    boolean ignoreCase;
    boolean invertMatch;
    boolean lineNumber;
    boolean countOnly;
    boolean filesWithMatches;
    boolean quiet;
    boolean recursive;
    Boolean withFilename;
    final List<String> patterns = new ArrayList<>();
    final List<String> operands = new ArrayList<>();
  }

  private static final class CompiledMatcher {
    final boolean streamableLiterals;
    final List<String> needles; // lower/upper folded if ignoreCase
    final boolean ignoreCase;
    final int maxNeedleLen;
    final boolean matchEmpty;
    final List<Pattern> regexes;

    CompiledMatcher(
        boolean fixedStrings, boolean ignoreCase, List<String> rawPatterns)
        throws PatternSyntaxException {
      this.ignoreCase = ignoreCase;
      boolean allLiteral = fixedStrings;
      if (!allLiteral) {
        allLiteral = true;
        for (String p : rawPatterns) {
          if (!isPlainLiteral(p)) {
            allLiteral = false;
            break;
          }
        }
      }
      this.streamableLiterals = allLiteral;
      this.needles = new ArrayList<>(rawPatterns.size());
      this.regexes = new ArrayList<>(rawPatterns.size());
      boolean empty = false;
      int maxLen = 0;
      if (allLiteral) {
        for (String p : rawPatterns) {
          if (p.isEmpty()) {
            empty = true;
          } else {
            String norm = ignoreCase ? foldCase(p) : p;
            needles.add(norm);
            if (norm.length() > maxLen) maxLen = norm.length();
          }
        }
      } else {
        int flags = ignoreCase ? (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE) : 0;
        for (String p : rawPatterns) {
          if (p.isEmpty()) {
            empty = true;
          } else {
            regexes.add(Pattern.compile(p, flags));
          }
        }
      }
      this.matchEmpty = empty;
      this.maxNeedleLen = maxLen;
    }

    boolean matches(CharSequence line) {
      if (matchEmpty) return true;
      if (streamableLiterals) {
        String candidate =
            ignoreCase ? foldCase(line.toString()) : line.toString();
        for (String needle : needles) {
          if (candidate.indexOf(needle) >= 0) return true;
        }
        return false;
      }
      for (Pattern regex : regexes) {
        CommandScope.check();
        if (regex.matcher(line).find()) return true;
      }
      return false;
    }

    private static boolean isPlainLiteral(String pattern) {
      for (int i = 0; i < pattern.length(); i++) {
        char c = pattern.charAt(i);
        if ("\\^$.|?*+()[]{}".indexOf(c) >= 0) {
          return false;
        }
      }
      return true;
    }

    static String foldCase(String s) {
      return s.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }
  }

  private record FileOutcome(long selectedCount, boolean quietMatched, boolean error) {}

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    Options opts = new Options();
    boolean parseFlags = true;

    for (int i = 0; i < args.length; i++) {
      CommandScope.check();
      String arg = args[i];
      if (parseFlags && arg.equals("--")) {
        parseFlags = false;
        continue;
      }
      if (parseFlags && arg.startsWith("-") && arg.length() > 1) {
        int pos = 1;
        while (pos < arg.length()) {
          char flag = arg.charAt(pos);
          switch (flag) {
            case 'F' -> {
              opts.fixedStrings = true;
              pos++;
            }
            case 'E' -> {
              opts.fixedStrings = false;
              pos++;
            }
            case 'i' -> {
              opts.ignoreCase = true;
              pos++;
            }
            case 'v' -> {
              opts.invertMatch = true;
              pos++;
            }
            case 'n' -> {
              opts.lineNumber = true;
              pos++;
            }
            case 'c' -> {
              opts.countOnly = true;
              pos++;
            }
            case 'l' -> {
              opts.filesWithMatches = true;
              pos++;
            }
            case 'q' -> {
              opts.quiet = true;
              pos++;
            }
            case 'H' -> {
              opts.withFilename = Boolean.TRUE;
              pos++;
            }
            case 'h' -> {
              opts.withFilename = Boolean.FALSE;
              pos++;
            }
            case 'r', 'R' -> {
              opts.recursive = true;
              pos++;
            }
            case 'e' -> {
              String pat;
              if (pos + 1 < arg.length()) {
                pat = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                pat = args[++i];
                pos = arg.length();
              } else {
                err.println("grep: option requires an argument: -e");
                err.flush();
                return 2;
              }
              opts.patterns.add(pat);
            }
            default -> {
              err.println("grep: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        opts.operands.add(arg);
      }
    }

    if (opts.patterns.isEmpty()) {
      if (opts.operands.isEmpty()) {
        err.println("grep: missing pattern");
        err.flush();
        return 2;
      }
      opts.patterns.add(opts.operands.remove(0));
    }

    CompiledMatcher matcher;
    try {
      matcher = new CompiledMatcher(opts.fixedStrings, opts.ignoreCase, opts.patterns);
    } catch (PatternSyntaxException invalidRegex) {
      err.println("grep: invalid regular expression: " + invalidRegex.getMessage());
      err.flush();
      return 2;
    }

    if (opts.operands.isEmpty()) {
      if (opts.recursive) {
        opts.operands.add(".");
      } else {
        opts.operands.add("-");
      }
    }

    boolean showName =
        opts.withFilename != null
            ? opts.withFilename.booleanValue()
            : (opts.recursive || opts.operands.size() > 1);

    boolean anySelected = false;
    boolean anyError = false;

    for (String operand : opts.operands) {
      CommandScope.check();
      FileOutcome outcome =
          processOperand(cwd, operand, in, out, err, opts, matcher, showName);
      if (outcome.quietMatched()) {
        out.flush();
        return 0;
      }
      if (outcome.selectedCount() > 0) {
        anySelected = true;
      }
      if (outcome.error()) {
        anyError = true;
      }
    }

    CommandScope.check();
    out.flush();
    if (anyError) return 2;
    return anySelected ? 0 : 1;
  }

  private static FileOutcome processOperand(
      Path cwd,
      String operand,
      InputStream in,
      PrintStream out,
      PrintStream err,
      Options opts,
      CompiledMatcher matcher,
      boolean showName) {
    if (operand.equals("-")) {
      try {
        InputStream stdIn = CommandScope.input(in);
        if (opts.quiet || opts.filesWithMatches) {
          stdIn = new LineSteppingInputStream(stdIn);
        }
        return scanStream(stdIn, "(standard input)", out, opts, matcher, showName);
      } catch (IOException failure) {
        CommandScope.check();
        err.println("grep: (standard input): " + failure.getMessage());
        err.flush();
        return new FileOutcome(0, false, true);
      }
    }

    Path path;
    try {
      path = CoreutilsIo.resolveOperand(cwd, operand);
    } catch (IOException failure) {
      err.println("grep: " + operand + ": " + failure.getMessage());
      err.flush();
      return new FileOutcome(0, false, true);
    }

    BasicFileAttributes attrs;
    try {
      attrs =
          opts.recursive
              ? Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
              : Files.readAttributes(path, BasicFileAttributes.class);
    } catch (IOException failure) {
      CommandScope.check();
      err.println("grep: " + operand + ": " + failure.getMessage());
      err.flush();
      return new FileOutcome(0, false, true);
    }

    if (attrs.isDirectory()) {
      if (!opts.recursive) {
        err.println("grep: " + operand + ": Is a directory");
        err.flush();
        return new FileOutcome(0, false, true);
      }
      return scanDirectory(path, operand, out, err, opts, matcher, true);
    }

    if (opts.recursive && attrs.isSymbolicLink()) {
      return new FileOutcome(0, false, false);
    }

    try (InputStream fileIn = Files.newInputStream(path)) {
      return scanStream(fileIn, operand, out, opts, matcher, showName);
    } catch (IOException failure) {
      CommandScope.check();
      err.println("grep: " + operand + ": " + failure.getMessage());
      err.flush();
      return new FileOutcome(0, false, true);
    }
  }

  /**
   * Reads at most one {@code '\n'}-terminated line per {@link #read(byte[], int, int)} call so
   * early-stopping modes ({@code grep -q}, {@code grep -l}) on borrowed {@code stdin} never consume
   * subsequent shell commands after a matching line.
   */
  private static final class LineSteppingInputStream extends InputStream {
    private final InputStream delegate;

    LineSteppingInputStream(InputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read() throws IOException {
      return delegate.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len <= 0) return 0;
      int first = delegate.read();
      if (first == -1) return -1;
      b[off] = (byte) first;
      if (first == '\n') return 1;
      int count = 1;
      while (count < len) {
        int next = delegate.read();
        if (next == -1) break;
        b[off + count++] = (byte) next;
        if (next == '\n') break;
      }
      return count;
    }
  }

  private static FileOutcome scanDirectory(
      Path dir,
      String displayPrefix,
      PrintStream out,
      PrintStream err,
      Options opts,
      CompiledMatcher matcher,
      boolean showName) {
    CommandScope.check();
    List<Path> children;
    try (Stream<Path> list = Files.list(dir)) {
      children =
          list.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
    } catch (IOException failure) {
      CommandScope.check();
      err.println("grep: " + displayPrefix + ": " + failure.getMessage());
      err.flush();
      return new FileOutcome(0, false, true);
    }

    long totalSelected = 0;
    boolean anyError = false;
    String base =
        displayPrefix.endsWith("/")
            ? displayPrefix.substring(0, displayPrefix.length() - 1)
            : displayPrefix;

    for (Path child : children) {
      CommandScope.check();
      String childLabel =
          base.equals(".")
              ? child.getFileName().toString()
              : base + "/" + child.getFileName().toString();
      try {
        BasicFileAttributes attrs =
            Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) {
          continue;
        }
        FileOutcome sub;
        if (attrs.isDirectory()) {
          sub = scanDirectory(child, childLabel, out, err, opts, matcher, showName);
        } else {
          try (InputStream fileIn = Files.newInputStream(child)) {
            sub = scanStream(fileIn, childLabel, out, opts, matcher, showName);
          }
        }
        if (sub.quietMatched()) return sub;
        totalSelected += sub.selectedCount();
        if (sub.error()) anyError = true;
      } catch (IOException failure) {
        CommandScope.check();
        err.println("grep: " + childLabel + ": " + failure.getMessage());
        err.flush();
        anyError = true;
      }
    }
    return new FileOutcome(totalSelected, false, anyError);
  }

  private static FileOutcome scanStream(
      InputStream input,
      String label,
      PrintStream out,
      Options opts,
      CompiledMatcher matcher,
      boolean showName)
      throws IOException {
    LineScanner scanner = new LineScanner(label, out, opts, matcher, showName);
    try {
      CoreutilsIo.readUtf8Chunks(input, scanner::acceptChunk);
      scanner.finishEof();
      if (!opts.quiet && !opts.filesWithMatches && opts.countOnly) {
        if (showName) {
          out.println(label + ":" + scanner.selectedLines);
        } else {
          out.println(scanner.selectedLines);
        }
      }
      return new FileOutcome(scanner.selectedLines, scanner.quietMatched, false);
    } finally {
      scanner.close();
    }
  }

  private static final class LineScanner implements AutoCloseable {
    private final String label;
    private final PrintStream out;
    private final Options opts;
    private final CompiledMatcher matcher;
    private final boolean showName;
    private final boolean emitLineText;

    private final StringBuilder memLine = new StringBuilder(1024);
    private final StringBuilder slidingTail = new StringBuilder();
    private boolean pendingCr;
    private long lineNo = 1L;
    long selectedLines;
    boolean quietMatched;

    // Oversized line state (> IN_MEMORY_LINE_CHARS)
    private boolean oversized;
    private boolean oversizedLiteralMatched;
    private boolean oversizedStreamingToOut;
    private Path literalSpillPath;
    private OutputStream literalSpillOut;

    private Path regexSpillPath;
    private SeekableByteChannel regexSpillChannel;
    private long regexSpillChars;
    private final ByteBuffer regexWriteBuf = ByteBuffer.allocate(CoreutilsIo.CHUNK_CHARS * 2);

    LineScanner(
        String label,
        PrintStream out,
        Options opts,
        CompiledMatcher matcher,
        boolean showName) {
      this.label = label;
      this.out = out;
      this.opts = opts;
      this.matcher = matcher;
      this.showName = showName;
      this.emitLineText = !opts.quiet && !opts.filesWithMatches && !opts.countOnly;
    }

    boolean acceptChunk(char[] buf, int len) throws IOException {
      int segStart = 0;
      for (int i = 0; i < len; i++) {
        char ch = buf[i];
        if (pendingCr) {
          pendingCr = false;
          if (ch == '\n') {
            if (!completeLine()) return false;
            segStart = i + 1;
            continue;
          }
          appendSegment(new char[] {'\r'}, 0, 1);
        }
        if (ch == '\r') {
          if (i > segStart) {
            appendSegment(buf, segStart, i - segStart);
          }
          pendingCr = true;
          segStart = i + 1;
          continue;
        }
        if (ch == '\n') {
          if (i > segStart) {
            appendSegment(buf, segStart, i - segStart);
          }
          if (!completeLine()) return false;
          segStart = i + 1;
        }
      }
      if (segStart < len) {
        appendSegment(buf, segStart, len - segStart);
      }
      return !out.checkError();
    }

    void finishEof() throws IOException {
      if (quietMatched || (opts.filesWithMatches && selectedLines > 0)) {
        return;
      }
      if (pendingCr) {
        pendingCr = false;
        appendSegment(new char[] {'\r'}, 0, 1);
      }
      if (oversized || memLine.length() > 0) {
        completeLine();
      }
    }

    private void appendSegment(char[] buf, int off, int len) throws IOException {
      if (len <= 0) return;
      if (!oversized && memLine.length() + len <= IN_MEMORY_LINE_CHARS) {
        memLine.append(buf, off, len);
        return;
      }

      if (!oversized) {
        transitionToOversized();
      }

      if (matcher.streamableLiterals) {
        appendOversizedLiteral(buf, off, len);
      } else {
        appendOversizedRegex(buf, off, len);
      }
    }

    private void transitionToOversized() throws IOException {
      oversized = true;
      if (matcher.streamableLiterals) {
        oversizedLiteralMatched = matcher.matches(memLine);
        keepSlidingTail(memLine);
        if (emitLineText) {
          if (!opts.invertMatch && oversizedLiteralMatched) {
            oversizedStreamingToOut = true;
            writeLinePrefix();
            out.print(memLine);
          } else {
            openLiteralSpillForWrite();
            writeCharsUtf8(literalSpillOut, memLine);
          }
        }
        memLine.setLength(0);
      } else {
        ensureRegexSpillChannel();
        regexSpillChannel.position(0L);
        regexSpillChannel.truncate(0L);
        regexSpillChars = 0L;
        char[] initial = new char[memLine.length()];
        memLine.getChars(0, memLine.length(), initial, 0);
        memLine.setLength(0);
        appendOversizedRegex(initial, 0, initial.length);
      }
    }

    private void appendOversizedLiteral(char[] buf, int off, int len) throws IOException {
      if (!oversizedLiteralMatched) {
        String chunk = new String(buf, off, len);
        String window = slidingTail + chunk;
        if (matcher.matches(window)) {
          oversizedLiteralMatched = true;
        }
        keepSlidingTail(window);
      }

      if (!emitLineText) {
        return;
      }

      if (oversizedStreamingToOut) {
        out.print(new String(buf, off, len));
        return;
      }

      if (!opts.invertMatch && oversizedLiteralMatched) {
        // Match just occurred: flush spilled prefix to stdout and switch to direct streaming!
        oversizedStreamingToOut = true;
        writeLinePrefix();
        if (literalSpillOut != null) {
          literalSpillOut.close();
          literalSpillOut = null;
          streamFileToOut(literalSpillPath);
        }
        out.print(new String(buf, off, len));
      } else {
        writeCharsUtf8(literalSpillOut, new String(buf, off, len));
      }
    }

    private void appendOversizedRegex(char[] buf, int off, int len) throws IOException {
      if (regexSpillChars + len > Integer.MAX_VALUE) {
        throw new IOException(
            "single regex line exceeds 2,147,483,647 UTF-16 code units; use -F for unbounded literal streaming");
      }
      int idx = off;
      int end = off + len;
      while (idx < end) {
        CommandScope.check();
        regexWriteBuf.clear();
        int batch = Math.min(end - idx, regexWriteBuf.capacity() / 2);
        for (int i = 0; i < batch; i++) {
          regexWriteBuf.putChar(buf[idx + i]);
        }
        regexWriteBuf.flip();
        while (regexWriteBuf.hasRemaining()) {
          regexSpillChannel.write(regexWriteBuf);
        }
        idx += batch;
        regexSpillChars += batch;
      }
    }

    private boolean completeLine() throws IOException {
      CommandScope.check();
      boolean selected;
      if (!oversized) {
        boolean rawMatch = matcher.matches(memLine);
        selected = opts.invertMatch ? !rawMatch : rawMatch;
        if (selected) {
          selectedLines++;
          if (opts.quiet) {
            quietMatched = true;
            memLine.setLength(0);
            return false;
          }
          if (opts.filesWithMatches) {
            out.println(label);
            memLine.setLength(0);
            return false;
          }
          if (emitLineText) {
            writeLinePrefix();
            out.println(memLine);
          }
        }
        memLine.setLength(0);
      } else if (matcher.streamableLiterals) {
        selected = opts.invertMatch ? !oversizedLiteralMatched : oversizedLiteralMatched;
        if (literalSpillOut != null) {
          literalSpillOut.close();
          literalSpillOut = null;
        }
        if (selected) {
          selectedLines++;
          if (opts.quiet) {
            quietMatched = true;
            resetOversizedState();
            return false;
          }
          if (opts.filesWithMatches) {
            out.println(label);
            resetOversizedState();
            return false;
          }
          if (emitLineText) {
            if (oversizedStreamingToOut) {
              out.println();
            } else {
              writeLinePrefix();
              if (literalSpillPath != null && Files.exists(literalSpillPath)) {
                streamFileToOut(literalSpillPath);
              }
              out.println();
            }
          }
        }
        resetOversizedState();
      } else {
        PagedChannelCharSequence seq =
            new PagedChannelCharSequence(regexSpillChannel, (int) regexSpillChars);
        boolean rawMatch = matcher.matches(seq);
        selected = opts.invertMatch ? !rawMatch : rawMatch;
        if (selected) {
          selectedLines++;
          if (opts.quiet) {
            quietMatched = true;
            resetOversizedState();
            return false;
          }
          if (opts.filesWithMatches) {
            out.println(label);
            resetOversizedState();
            return false;
          }
          if (emitLineText) {
            writeLinePrefix();
            streamCharSequenceToOut(seq);
            out.println();
          }
        }
        resetOversizedState();
      }

      lineNo++;
      return !out.checkError();
    }

    private void resetOversizedState() throws IOException {
      oversized = false;
      oversizedLiteralMatched = false;
      oversizedStreamingToOut = false;
      slidingTail.setLength(0);
      if (literalSpillOut != null) {
        literalSpillOut.close();
        literalSpillOut = null;
      }
      if (literalSpillPath != null && Files.exists(literalSpillPath)) {
        Files.newOutputStream(literalSpillPath, StandardOpenOption.TRUNCATE_EXISTING).close();
      }
      if (regexSpillChannel != null) {
        regexSpillChannel.position(0L);
        regexSpillChannel.truncate(0L);
        regexSpillChars = 0L;
      }
    }

    private void keepSlidingTail(CharSequence source) {
      int keep = Math.max(0, matcher.maxNeedleLen - 1);
      slidingTail.setLength(0);
      if (keep == 0 || source.length() == 0) return;
      int start = Math.max(0, source.length() - keep);
      slidingTail.append(source, start, source.length());
    }

    private void writeLinePrefix() {
      if (showName) {
        out.print(label);
        out.print(':');
      }
      if (opts.lineNumber) {
        out.print(lineNo);
        out.print(':');
      }
    }

    private void openLiteralSpillForWrite() throws IOException {
      if (literalSpillPath == null) {
        literalSpillPath = Files.createTempFile("jbox-grep-lit-", ".tmp");
      }
      literalSpillOut =
          Files.newOutputStream(
              literalSpillPath,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE);
    }

    private void ensureRegexSpillChannel() throws IOException {
      if (regexSpillPath == null) {
        regexSpillPath = Files.createTempFile("jbox-grep-rx-", ".tmp");
        regexSpillChannel =
            Files.newByteChannel(
                regexSpillPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING);
      }
    }

    private static void writeCharsUtf8(OutputStream target, CharSequence chars) throws IOException {
      byte[] bytes = chars.toString().getBytes(StandardCharsets.UTF_8);
      target.write(bytes);
    }

    private void streamFileToOut(Path path) throws IOException {
      byte[] buf = new byte[CoreutilsIo.CHUNK_BYTES];
      try (InputStream spillIn = Files.newInputStream(path)) {
        while (true) {
          CommandScope.check();
          int read = spillIn.read(buf);
          CommandScope.check();
          if (read == -1) break;
          out.write(buf, 0, read);
          if (out.checkError()) break;
        }
      }
    }

    private void streamCharSequenceToOut(PagedChannelCharSequence seq) {
      int total = seq.length();
      char[] chunk = new char[CoreutilsIo.CHUNK_CHARS];
      int pos = 0;
      while (pos < total) {
        CommandScope.check();
        int n = Math.min(chunk.length, total - pos);
        for (int i = 0; i < n; i++) {
          chunk[i] = seq.charAt(pos + i);
        }
        out.print(new String(chunk, 0, n));
        if (out.checkError()) break;
        pos += n;
      }
    }

    @Override
    public void close() {
      if (literalSpillOut != null) {
        try {
          literalSpillOut.close();
        } catch (IOException ignored) {
        }
      }
      if (literalSpillPath != null) {
        try {
          Files.deleteIfExists(literalSpillPath);
        } catch (IOException ignored) {
        }
      }
      if (regexSpillChannel != null) {
        try {
          regexSpillChannel.close();
        } catch (IOException ignored) {
        }
      }
      if (regexSpillPath != null) {
        try {
          Files.deleteIfExists(regexSpillPath);
        } catch (IOException ignored) {
        }
      }
    }
  }

  /**
   * 64 KB paged {@link CharSequence} backed by a temporary UTF-16 {@link SeekableByteChannel} so
   * {@link Pattern#matcher(CharSequence)} can evaluate oversized single lines without holding the
   * line in JVM heap.
   */
  private static final class PagedChannelCharSequence implements CharSequence {
    private static final int PAGE_CHARS = 32_768; // 64 KB per page
    private final SeekableByteChannel channel;
    private final int offset;
    private final int length;
    private final char[] pageA = new char[PAGE_CHARS];
    private final char[] pageB = new char[PAGE_CHARS];
    private final ByteBuffer ioBuf = ByteBuffer.allocate(PAGE_CHARS * 2);
    private int pageAIndex = -1;
    private int pageALen;
    private int pageBIndex = -1;
    private int pageBLen;
    private boolean evictA = true;

    PagedChannelCharSequence(SeekableByteChannel channel, int length) {
      this(channel, 0, length);
    }

    private PagedChannelCharSequence(SeekableByteChannel channel, int offset, int length) {
      this.channel = channel;
      this.offset = offset;
      this.length = length;
    }

    @Override
    public int length() {
      return length;
    }

    @Override
    public char charAt(int index) {
      if (index < 0 || index >= length) {
        throw new IndexOutOfBoundsException(index);
      }
      int globalIndex = offset + index;
      int pageIdx = globalIndex / PAGE_CHARS;
      int inPage = globalIndex % PAGE_CHARS;
      if (pageIdx == pageAIndex && inPage < pageALen) {
        return pageA[inPage];
      }
      if (pageIdx == pageBIndex && inPage < pageBLen) {
        return pageB[inPage];
      }
      return loadPageAndGet(pageIdx, inPage);
    }

    private char loadPageAndGet(int pageIdx, int inPage) {
      CommandScope.check();
      char[] target = evictA ? pageA : pageB;
      long bytePos = (long) pageIdx * PAGE_CHARS * 2L;
      try {
        channel.position(bytePos);
        ioBuf.clear();
        while (ioBuf.hasRemaining()) {
          int r = channel.read(ioBuf);
          if (r < 0) break;
        }
        ioBuf.flip();
        int charsRead = ioBuf.remaining() / 2;
        for (int i = 0; i < charsRead; i++) {
          target[i] = ioBuf.getChar();
        }
        if (evictA) {
          pageAIndex = pageIdx;
          pageALen = charsRead;
        } else {
          pageBIndex = pageIdx;
          pageBLen = charsRead;
        }
        evictA = !evictA;
        return target[inPage];
      } catch (IOException failure) {
        throw new IllegalStateException("Failed reading regex spill page", failure);
      }
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      if (start < 0 || end < start || end > length) {
        throw new IndexOutOfBoundsException("[" + start + ", " + end + ") of " + length);
      }
      if (end - start <= PAGE_CHARS) {
        StringBuilder sb = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
          sb.append(charAt(i));
        }
        return sb.toString();
      }
      return new PagedChannelCharSequence(channel, offset + start, end - start);
    }

    @Override
    public String toString() {
      StringBuilder sb = new StringBuilder(length);
      for (int i = 0; i < length; i++) {
        sb.append(charAt(i));
      }
      return sb.toString();
    }
  }
}

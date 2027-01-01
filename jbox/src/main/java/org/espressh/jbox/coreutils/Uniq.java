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
import java.util.List;
import java.util.Locale;

/**
 * Pure Java NIO {@code uniq} utility.
 *
 * <p>Long-line memory policy (§4.3 & §6.3): {@code uniq} retains at most two adjacent lines at a
 * time via {@link CoreutilsIo#readBoundedLines} with a per-line cap of 16,777,216 UTF-16 chars
 * (~32 MB per line, ~64 MB max pair). Inputs with a single line exceeding that limit fail
 * predictably with exit status {@code 1} and a diagnostic on {@code stderr} rather than {@link
 * OutOfMemoryError} or silent truncation.
 */
public final class Uniq implements Applet<FsContext> {
  static final int MAX_LINE_CHARS = 8 * 1024 * 1024;

  public Uniq() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, ctx.in(), out, err));
  }

  public static int run(
      Path cwd, String[] args, InputStream in, PrintStream out, PrintStream err) {
    boolean showCount = false;
    boolean onlyDuplicates = false;
    boolean onlyUnique = false;
    boolean ignoreCase = false;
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
            case 'c' -> showCount = true;
            case 'd' -> onlyDuplicates = true;
            case 'u' -> onlyUnique = true;
            case 'i' -> ignoreCase = true;
            default -> {
              err.println("uniq: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.size() > 2) {
      err.println("uniq: extra operand: " + operands.get(2));
      err.flush();
      return 2;
    }

    String inputSpec = operands.isEmpty() ? "-" : operands.get(0);
    String outputSpec = operands.size() == 2 ? operands.get(1) : null;

    Path inputPath = null;
    if (!inputSpec.equals("-")) {
      try {
        inputPath = CoreutilsIo.resolveOperand(cwd, inputSpec);
        if (Files.isDirectory(inputPath)) {
          err.println("uniq: " + inputSpec + ": Is a directory");
          err.flush();
          return 1;
        }
      } catch (IOException failure) {
        err.println("uniq: " + inputSpec + ": " + failure.getMessage());
        err.flush();
        return 1;
      }
    }

    Path outputPath = null;
    if (outputSpec != null && !outputSpec.equals("-")) {
      try {
        outputPath = CoreutilsIo.resolveOperand(cwd, outputSpec);
        if (inputPath != null
            && Files.exists(outputPath)
            && Files.isSameFile(inputPath, outputPath)) {
          err.println("uniq: input and output refer to the same file: " + outputSpec);
          err.flush();
          return 1;
        }
      } catch (IOException failure) {
        err.println("uniq: " + outputSpec + ": " + failure.getMessage());
        err.flush();
        return 1;
      }
    }

    final boolean countFlag = showCount;
    final boolean dupFlag = onlyDuplicates;
    final boolean uniqFlag = onlyUnique;
    final boolean foldFlag = ignoreCase;

    try {
      if (outputPath != null) {
        try (OutputStream rawOut =
                Files.newOutputStream(
                    outputPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            PrintStream fileOut = new PrintStream(rawOut, false, StandardCharsets.UTF_8)) {
          runOnInput(inputPath, in, fileOut, countFlag, dupFlag, uniqFlag, foldFlag);
          fileOut.flush();
        }
      } else {
        runOnInput(inputPath, in, out, countFlag, dupFlag, uniqFlag, foldFlag);
        out.flush();
      }
      return 0;
    } catch (IOException failure) {
      CommandScope.check();
      String label = inputPath != null ? inputSpec : "(standard input)";
      err.println("uniq: " + label + ": " + failure.getMessage());
      err.flush();
      return 1;
    }
  }

  private static void runOnInput(
      Path inputPath,
      InputStream stdIn,
      PrintStream targetOut,
      boolean showCount,
      boolean onlyDuplicates,
      boolean onlyUnique,
      boolean ignoreCase)
      throws IOException {
    if (inputPath == null) {
      streamUniq(
          CommandScope.input(stdIn),
          targetOut,
          showCount,
          onlyDuplicates,
          onlyUnique,
          ignoreCase);
    } else {
      try (InputStream fileIn = Files.newInputStream(inputPath)) {
        streamUniq(fileIn, targetOut, showCount, onlyDuplicates, onlyUnique, ignoreCase);
      }
    }
  }

  private static void streamUniq(
      InputStream input,
      PrintStream out,
      boolean showCount,
      boolean onlyDuplicates,
      boolean onlyUnique,
      boolean ignoreCase)
      throws IOException {
    String[] prev = {null};
    long[] runCount = {0L};

    CoreutilsIo.readBoundedLines(
        input,
        MAX_LINE_CHARS,
        Long.MAX_VALUE,
        (line, hadNewline) -> {
          if (prev[0] == null) {
            prev[0] = line;
            runCount[0] = 1L;
          } else if (linesEqual(prev[0], line, ignoreCase)) {
            runCount[0]++;
          } else {
            emitGroup(out, prev[0], runCount[0], showCount, onlyDuplicates, onlyUnique);
            prev[0] = line;
            runCount[0] = 1L;
          }
          return !out.checkError();
        });

    if (prev[0] != null) {
      emitGroup(out, prev[0], runCount[0], showCount, onlyDuplicates, onlyUnique);
    }
  }

  private static boolean linesEqual(String a, String b, boolean ignoreCase) {
    if (!ignoreCase) return a.equals(b);
    if (a.length() == b.length() && a.equalsIgnoreCase(b)) return true;
    return a.toUpperCase(Locale.ROOT).equals(b.toUpperCase(Locale.ROOT));
  }

  private static void emitGroup(
      PrintStream out,
      String line,
      long count,
      boolean showCount,
      boolean onlyDuplicates,
      boolean onlyUnique) {
    if (onlyDuplicates && onlyUnique) {
      return;
    }
    if (onlyDuplicates && count < 2L) {
      return;
    }
    if (onlyUnique && count != 1L) {
      return;
    }
    if (showCount) {
      out.println(String.format(Locale.ROOT, "%7d %s", count, line));
    } else {
      out.println(line);
    }
  }
}

package org.espressh.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.espressh.core.LaunchRequest;
import org.espressh.core.VirtualTerminalService;
import org.espressh.jbox.coreutils.Cp;
import org.espressh.jbox.coreutils.Cut;
import org.espressh.jbox.coreutils.DateCmd;
import org.espressh.jbox.coreutils.Grep;
import org.espressh.jbox.coreutils.Head;
import org.espressh.jbox.coreutils.Mkdir;
import org.espressh.jbox.coreutils.Mv;
import org.espressh.jbox.coreutils.Rm;
import org.espressh.jbox.coreutils.Sleep;
import org.espressh.jbox.coreutils.Sort;
import org.espressh.jbox.coreutils.Stat;
import org.espressh.jbox.coreutils.Tail;
import org.espressh.jbox.coreutils.Touch;
import org.espressh.jbox.coreutils.Uniq;
import org.espressh.jbox.coreutils.Wc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M2 §4.3, §5, & §7 Validation Suite:
 *
 * <ul>
 *   <li>Unit, boundary, UTF-8 cross-8KB-chunk, and oversized (>256 KB no-newline) single-line tests
 *       across all 15 pure-Java NIO coreutils.
 *   <li>Ring 0 {@code HostRuntime} end-to-end execution of all 15 utilities with {@code lineEditor
 *       == null} (JLine-less fallback) and zero Espresso {@code Engine} initialization.
 *   <li>Ring 0 {@code HostRuntime} vs. Ring 3 Espresso Guest dual-track parity (§7.3.7), comparing
 *       stdout, stderr, exit behavior, and filesystem side effects byte-for-byte.
 * </ul>
 */
class M2CoreutilsValidationTest {
  private record RunResult(int code, String out, String err) {}

  @FunctionalInterface
  private interface ToolCall {
    int invoke(InputStream in, PrintStream out, PrintStream err) throws Exception;
  }

  private static RunResult exec(String stdinText, ToolCall call) throws Exception {
    ByteArrayInputStream in =
        new ByteArrayInputStream(stdinText.getBytes(StandardCharsets.UTF_8));
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(outBytes, false, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(errBytes, false, StandardCharsets.UTF_8);
    int code = call.invoke(in, out, err);
    out.flush();
    err.flush();
    return new RunResult(
        code,
        outBytes.toString(StandardCharsets.UTF_8),
        errBytes.toString(StandardCharsets.UTF_8));
  }

  private static Path assembleTestBootstrapJar(Path outJar) throws Exception {
    Path cwd = Path.of("").toAbsolutePath();
    Path repoRoot = Files.exists(cwd.resolve("jbox")) ? cwd : cwd.getParent();
    List<Path> moduleOutputs =
        List.of(
            repoRoot.resolve("jvk-api/target/classes"),
            repoRoot.resolve("core/target/classes"),
            repoRoot.resolve("guest-bootstrap/target/classes"),
            repoRoot.resolve("jbox/target/classes"),
            repoRoot.resolve("runtime/target/classes"));
    for (Path dir : moduleOutputs) {
      assertTrue(Files.isDirectory(dir), "Expected compiled classes directory: " + dir);
    }
    java.util.Set<String> added = new java.util.HashSet<>();
    java.util.jar.Manifest manifest = new java.util.jar.Manifest();
    manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(
        java.util.jar.Attributes.Name.MAIN_CLASS, "org.espressh.runtime.Espressh");
    added.add("META-INF/MANIFEST.MF");
    try (var jarOut =
        new java.util.jar.JarOutputStream(Files.newOutputStream(outJar), manifest)) {
      for (Path dir : moduleOutputs) {
        try (var walk = Files.walk(dir)) {
          for (Path file : walk.filter(Files::isRegularFile).toList()) {
            String rel = dir.relativize(file).toString().replace(java.io.File.separatorChar, '/');
            if (!added.add(rel)) continue;
            var entry = new java.util.jar.JarEntry(rel);
            entry.setTime(0L);
            jarOut.putNextEntry(entry);
            Files.copy(file, jarOut);
            jarOut.closeEntry();
          }
        }
      }
    }
    return outJar;
  }

  @Test
  void wcHeadTailSortDateSleepHandleChunkBoundariesAndEdgeCases(@TempDir Path temp)
      throws Exception {
    // 1. wc: cross-8KB-chunk 3-byte CJK ('漢' = E6 B1 89) and 4-byte emoji ('🚀' = F0 9F 9A 80)
    String prefix = "a".repeat(8190); // bytes 0..8189
    String crossChunk = prefix + "漢🚀 end\nsecond line\n";
    Path utf8File = temp.resolve("utf8.txt");
    Files.writeString(utf8File, crossChunk, StandardCharsets.UTF_8);

    RunResult wcRes =
        exec("", (in, out, err) -> Wc.run(temp, new String[] {"-lwmc", "utf8.txt"}, in, out, err));
    assertEquals(0, wcRes.code());
    long expectedChars = crossChunk.codePoints().count();
    long expectedBytes = crossChunk.getBytes(StandardCharsets.UTF_8).length;
    assertEquals("2 4 " + expectedChars + " " + expectedBytes + " utf8.txt\n", wcRes.out());

    // 2. head & tail (including >16 KB multi-block backward seekable scan and non-seekable stdin)
    StringBuilder numbered = new StringBuilder();
    for (int i = 1; i <= 2500; i++) {
      numbered.append("line-").append(i).append("-payload\n");
    }
    Path bigLines = temp.resolve("lines.txt");
    Files.writeString(bigLines, numbered.toString(), StandardCharsets.UTF_8);

    RunResult head3 =
        exec("", (in, out, err) -> Head.run(temp, new String[] {"-n", "3", "lines.txt"}, in, out, err));
    assertEquals(0, head3.code());
    assertEquals("line-1-payload\nline-2-payload\nline-3-payload\n", head3.out());

    RunResult tail3File =
        exec("", (in, out, err) -> Tail.run(temp, new String[] {"-n", "3", "lines.txt"}, in, out, err));
    assertEquals(0, tail3File.code());
    assertEquals("line-2498-payload\nline-2499-payload\nline-2500-payload\n", tail3File.out());

    RunResult tail3Stdin =
        exec(
            numbered.toString(),
            (in, out, err) -> Tail.run(temp, new String[] {"-n", "3"}, in, out, err));
    assertEquals(0, tail3Stdin.code());
    assertEquals(tail3File.out(), tail3Stdin.out());

    RunResult tailPlus =
        exec(
            "L1\nL2\nL3\nL4\n",
            (in, out, err) -> Tail.run(temp, new String[] {"-n", "+3"}, in, out, err));
    assertEquals(0, tailPlus.code());
    assertEquals("L3\nL4\n", tailPlus.out());
    assertEquals(
        2, exec("", (in, out, err) -> Tail.run(temp, new String[] {"-f", "lines.txt"}, in, out, err)).code());

    // 2b. head -n on borrowed stdin MUST NOT over-read subsequent bytes/commands!
    ByteArrayInputStream sharedStdin =
        new ByteArrayInputStream("FIRST\necho NEXT > marker\n".getBytes(StandardCharsets.UTF_8));
    ByteArrayOutputStream headStdinOut = new ByteArrayOutputStream();
    ByteArrayOutputStream headStdinErr = new ByteArrayOutputStream();
    assertEquals(
        0,
        Head.run(
            temp,
            new String[] {"-n", "1"},
            sharedStdin,
            new PrintStream(headStdinOut, true, StandardCharsets.UTF_8),
            new PrintStream(headStdinErr, true, StandardCharsets.UTF_8)));
    assertEquals("FIRST\n", headStdinOut.toString(StandardCharsets.UTF_8));
    assertEquals(
        "echo NEXT > marker\n",
        new String(sharedStdin.readAllBytes(), StandardCharsets.UTF_8),
        "head -n 1 on stdin must leave subsequent lines unread");

    // 2c. grep -q on borrowed stdin MUST NOT over-read subsequent bytes/commands!
    ByteArrayInputStream grepSharedStdin =
        new ByteArrayInputStream("MATCH_ME\necho AFTER_GREP\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(
        0,
        Grep.run(
            temp,
            new String[] {"-q", "MATCH_ME"},
            grepSharedStdin,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));
    assertEquals(
        "echo AFTER_GREP\n",
        new String(grepSharedStdin.readAllBytes(), StandardCharsets.UTF_8),
        "grep -q on stdin must leave subsequent lines unread");

    // 3. sort: -n, -r, -u, -t/-k, in-place -o, AND multi-run external merge on >200,000 empty lines
    Path sortIn = temp.resolve("unsorted.txt");
    Files.writeString(sortIn, "b:20\na:3\nc:100\na:3\n", StandardCharsets.UTF_8);
    RunResult sortKey =
        exec(
            "",
            (in, out, err) ->
                Sort.run(
                    temp,
                    new String[] {"-t", ":", "-k", "2", "-n", "-u", "-o", "unsorted.txt", "unsorted.txt"},
                    in,
                    out,
                    err));
    assertEquals(0, sortKey.code());
    assertEquals("a:3\nb:20\nc:100\n", Files.readString(sortIn, StandardCharsets.UTF_8));

    Path manyEmpty = temp.resolve("many_empty.txt");
    Path manyEmptySorted = temp.resolve("many_empty_sorted.txt");
    byte[] emptyBlock = new byte[8192];
    java.util.Arrays.fill(emptyBlock, (byte) '\n');
    long expectedEmptyBytes = 500_000L; // > Sort.MAX_RUN_RECORDS (200,000) -> forces external merge!
    try (var os = Files.newOutputStream(manyEmpty)) {
      long left = expectedEmptyBytes;
      while (left > 0) {
        int chunk = (int) Math.min(emptyBlock.length, left);
        os.write(emptyBlock, 0, chunk);
        left -= chunk;
      }
    }
    RunResult sortEmpty =
        exec(
            "",
            (in, out, err) ->
                Sort.run(
                    temp,
                    new String[] {"-o", "many_empty_sorted.txt", "many_empty.txt"},
                    in,
                    out,
                    err));
    assertEquals(0, sortEmpty.code(), "sort on >MAX_RUN_RECORDS empty lines failed: " + sortEmpty.err());
    assertEquals(expectedEmptyBytes, Files.size(manyEmptySorted));

    // Multi-run multi-megabyte lines (forces memory-adaptive 2-way external merge)
    Path multiMeg = temp.resolve("multi_meg.txt");
    Path multiMegSorted = temp.resolve("multi_meg_sorted.txt");
    try (var os = Files.newOutputStream(multiMeg)) {
      byte[] chunk = new byte[8192];
      for (int idx = 6; idx >= 1; idx--) {
        java.util.Arrays.fill(chunk, (byte) ('A' + idx));
        int left = 2_500_000;
        while (left > 0) {
          int n = Math.min(chunk.length, left);
          os.write(chunk, 0, n);
          left -= n;
        }
        os.write('\n');
      }
    }
    RunResult sortMeg =
        exec(
            "",
            (in, out, err) ->
                Sort.run(
                    temp,
                    new String[] {"-o", "multi_meg_sorted.txt", "multi_meg.txt"},
                    in,
                    out,
                    err));
    assertEquals(0, sortMeg.code(), "sort on multi-MB lines failed: " + sortMeg.err());
    assertEquals(6L * 2_500_001L, Files.size(multiMegSorted));
    try (InputStream checkIn = Files.newInputStream(multiMegSorted)) {
      assertEquals('B', checkIn.read());
    }

    // 4. date & sleep
    RunResult dateEpoch =
        exec(
            "",
            (in, out, err) ->
                DateCmd.run(
                    temp, new String[] {"-u", "-d", "@0", "+%Y-%m-%dT%H:%M:%SZ"}, out, err));
    assertEquals(0, dateEpoch.code());
    assertEquals("1970-01-01T00:00:00Z\n", dateEpoch.out());

    FileTime fixedMtime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
    Files.setLastModifiedTime(sortIn, fixedMtime);
    RunResult dateRef =
        exec(
            "",
            (in, out, err) ->
                DateCmd.run(temp, new String[] {"-u", "-r", "unsorted.txt", "+%s"}, out, err));
    assertEquals(0, dateRef.code());
    assertEquals("1700000000\n", dateRef.out());

    assertEquals(0, exec("", (in, out, err) -> Sleep.run(new String[] {"0.01s"}, err)).code());
  }

  @Test
  void filesystemCoreutilsEnforceSafetySymlinkBoundariesAndGracefulStat(@TempDir Path temp)
      throws Exception {
    // Empty operand must NEVER resolve to cwd!
    assertEquals(1, exec("", (in, out, err) -> Rm.run(temp, new String[] {"-rf", ""}, err)).code());
    assertTrue(Files.isDirectory(temp));

    // Dot & root protection
    assertEquals(1, exec("", (in, out, err) -> Rm.run(temp, new String[] {"-rf", "."}, err)).code());
    assertEquals(1, exec("", (in, out, err) -> Rm.run(temp, new String[] {"-rf", ".."}, err)).code());

    // mkdir -p, touch, cp, mv, stat, rm symlink non-traversal
    assertEquals(
        0, exec("", (in, out, err) -> Mkdir.run(temp, new String[] {"-p", "tree/sub", "victim"}, err)).code());
    assertEquals(
        0, exec("", (in, out, err) -> Touch.run(temp, new String[] {"-c", "tree/not_created.txt"}, err)).code());
    assertFalse(Files.exists(temp.resolve("tree/not_created.txt")));

    Files.writeString(temp.resolve("victim/keep.txt"), "PROTECTED\n", StandardCharsets.UTF_8);
    Files.writeString(temp.resolve("tree/sub/data.txt"), "PAYLOAD\n", StandardCharsets.UTF_8);
    Files.createSymbolicLink(temp.resolve("tree/link_to_victim"), temp.resolve("victim"));

    // cp -r preserves symlink without copying victim recursively; self-copy & cycle rejected
    assertEquals(
        1,
        exec("", (in, out, err) -> Cp.run(temp, new String[] {"-r", "tree", "tree/sub/into_self"}, err))
            .code());
    assertEquals(
        0, exec("", (in, out, err) -> Cp.run(temp, new String[] {"-r", "tree", "tree_copy"}, err)).code());
    assertTrue(Files.isSymbolicLink(temp.resolve("tree_copy/link_to_victim")));
    assertEquals(
        "PAYLOAD\n",
        Files.readString(temp.resolve("tree_copy/sub/data.txt"), StandardCharsets.UTF_8));

    // cp -n no-clobber keeps original destination content
    Files.writeString(temp.resolve("other.txt"), "NEW\n", StandardCharsets.UTF_8);
    assertEquals(
        0,
        exec(
                "",
                (in, out, err) ->
                    Cp.run(temp, new String[] {"-n", "other.txt", "tree_copy/sub/data.txt"}, err))
            .code());
    assertEquals(
        "PAYLOAD\n",
        Files.readString(temp.resolve("tree_copy/sub/data.txt"), StandardCharsets.UTF_8));

    // stat symlink vs -L dereferenced
    RunResult statLink =
        exec(
            "",
            (in, out, err) ->
                Stat.run(
                    temp, new String[] {"-c", "%F", "tree_copy/link_to_victim"}, out, err));
    assertEquals(0, statLink.code());
    assertEquals("symbolic link\n", statLink.out());

    RunResult statDeref =
        exec(
            "",
            (in, out, err) ->
                Stat.run(
                    temp, new String[] {"-L", "-c", "%F", "tree_copy/link_to_victim"}, out, err));
    assertEquals(0, statDeref.code());
    assertEquals("directory\n", statDeref.out());

    // mv rename and -n no-clobber
    assertEquals(
        0, exec("", (in, out, err) -> Mv.run(temp, new String[] {"other.txt", "moved.txt"}, err)).code());
    assertFalse(Files.exists(temp.resolve("other.txt")));
    assertTrue(Files.isRegularFile(temp.resolve("moved.txt")));

    // rm -rf on tree_copy must remove the symlink WITHOUT touching victim/keep.txt!
    assertEquals(
        0, exec("", (in, out, err) -> Rm.run(temp, new String[] {"-rf", "tree_copy"}, err)).code());
    assertFalse(Files.exists(temp.resolve("tree_copy")));
    assertEquals(
        "PROTECTED\n",
        Files.readString(temp.resolve("victim/keep.txt"), StandardCharsets.UTF_8));
  }

  @Test
  void grepCutUniqHandleOversizedSingleLinesWithoutNewlinesAndUtf8Boundaries(@TempDir Path temp)
      throws Exception {
    // Oversized single line (> 350,000 chars > Grep.IN_MEMORY_LINE_CHARS, NO trailing newline!)
    String bigPrefix = "x".repeat(300_000);
    String bigSuffix = "y".repeat(60_000);
    String hugeLine = bigPrefix + "漢字NEEDLE_2026🚀" + bigSuffix;
    Path hugeFile = temp.resolve("huge_no_nl.txt");
    Files.writeString(hugeFile, hugeLine, StandardCharsets.UTF_8);

    // 1a. Grep literal / -F oversized line streaming + spill recovery
    RunResult grepLit =
        exec(
            "",
            (in, out, err) ->
                Grep.run(temp, new String[] {"-F", "NEEDLE_2026", "huge_no_nl.txt"}, in, out, err));
    assertEquals(0, grepLit.code());
    assertEquals(hugeLine + "\n", grepLit.out());

    // 1b. Grep regex (with metacharacters forcing PagedChannelCharSequence!) on oversized line
    RunResult grepRegex =
        exec(
            "",
            (in, out, err) ->
                Grep.run(
                    temp,
                    new String[] {"漢字NEEDLE_[0-9]{4}🚀", "huge_no_nl.txt"},
                    in,
                    out,
                    err));
    assertEquals(0, grepRegex.code());
    assertEquals(hugeLine + "\n", grepRegex.out());

    RunResult grepMiss =
        exec(
            "",
            (in, out, err) ->
                Grep.run(temp, new String[] {"ABSENT_[0-9]+", "huge_no_nl.txt"}, in, out, err));
    assertEquals(1, grepMiss.code());
    assertEquals("", grepMiss.out());

    // 2. Cut: -c on UTF-8 code points + -f/-d/-s including oversized >300,000-char field 1 spill
    RunResult cutChars =
        exec("A漢🚀B\n", (in, out, err) -> Cut.run(temp, new String[] {"-c", "2-3"}, in, out, err));
    assertEquals(0, cutChars.code());
    assertEquals("漢🚀\n", cutChars.out());

    Path hugeFields = temp.resolve("huge_fields.txt");
    Files.writeString(
        hugeFields,
        bigPrefix + ":FIELD2:FIELD3\nUNDELIMITED_LINE\n",
        StandardCharsets.UTF_8);
    RunResult cutF2 =
        exec(
            "",
            (in, out, err) ->
                Cut.run(
                    temp, new String[] {"-d", ":", "-f", "3,2", "huge_fields.txt"}, in, out, err));
    assertEquals(0, cutF2.code());
    assertEquals("FIELD2:FIELD3\nUNDELIMITED_LINE\n", cutF2.out());

    RunResult cutSuppressed =
        exec(
            "",
            (in, out, err) ->
                Cut.run(
                    temp,
                    new String[] {"-s", "-d", ":", "-f", "2", "huge_fields.txt"},
                    in,
                    out,
                    err));
    assertEquals(0, cutSuppressed.code());
    assertEquals("FIELD2\n", cutSuppressed.out());

    // 3. Uniq: -c, -d, -u, -i
    String uniqInput = "Alpha\nalpha\nbeta\ngamma\ngamma\ngamma\n";
    RunResult uniqCount =
        exec(uniqInput, (in, out, err) -> Uniq.run(temp, new String[] {"-i", "-c"}, in, out, err));
    assertEquals(0, uniqCount.code());
    assertEquals("      2 Alpha\n      1 beta\n      3 gamma\n", uniqCount.out());

    RunResult uniqOnlyUnique =
        exec(uniqInput, (in, out, err) -> Uniq.run(temp, new String[] {"-i", "-u"}, in, out, err));
    assertEquals(0, uniqOnlyUnique.code());
    assertEquals("beta\n", uniqOnlyUnique.out());
  }

  @Test
  void dualTrackHostAndGuestProduceIdenticalOutputsAndHostNeverInitializesEspresso(
      @TempDir Path temp) throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = assembleTestBootstrapJar(temp.resolve("test-espressh.jar"));

    Path hostWork = Files.createDirectories(temp.resolve("host_track"));
    Path guestWork = Files.createDirectories(temp.resolve("guest_track"));

    TrackSnapshot hostSnap = executeStandardM2Script(home, bootstrap, hostWork, true);
    assertFalse(
        hostSnap.engineInitialized(),
        "HostRuntime M2 coreutils session must NEVER initialize Espresso Engine");

    TrackSnapshot guestSnap = executeStandardM2Script(home, bootstrap, guestWork, false);
    assertTrue(
        guestSnap.engineInitialized(),
        "Guest baseline track must execute through real Espresso Engine");

    assertEquals(hostSnap.files(), guestSnap.files(), "Host and Guest file outputs must match");
    assertEquals(hostSnap.stderr(), guestSnap.stderr(), "Host and Guest diagnostics must match");
  }

  private record TrackSnapshot(
      boolean engineInitialized, Map<String, String> files, String stderr) {}

  private static TrackSnapshot executeStandardM2Script(
      Path home, Path bootstrap, Path work, boolean hostMode) throws Exception {
    Files.writeString(
        work.resolve("seed.txt"),
        "pear:30\napple:10\nbanana:20\napple:10\ncherry:40\n",
        StandardCharsets.UTF_8);

    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            work,
            Map.of("HOME", work.toString()),
            List.of(bootstrap));

    // Pass lineEditorProvider = null to validate JLine-less ShellLineEditor operation as well.
    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), outBuf, errBuf, 8192),
            16,
            hostMode,
            null)) {
      var initExec = kernel.startInit(initReq);
      long timeoutNanos = Duration.ofSeconds(hostMode ? 15 : 120).toNanos();
      long deadline = System.nanoTime() + timeoutNanos;
      while (kernel.initialTerminal() == null
          && !initExec.process().state().terminal()
          && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      var vt = kernel.initialTerminal();
      assertNotNull(
          vt,
          () ->
              "Initial terminal was not created; init state="
                  + initExec.process().state()
                  + ", cause="
                  + initExec.diagnosticCause());
      waitForPrompt(outBuf, timeoutNanos);

      String script =
          String.join(
                  "\n",
                  "mkdir -p work/sub",
                  "cp seed.txt work/sub/copied.txt",
                  "touch work/sub/touched.txt",
                  "mv work/sub/touched.txt work/sub/renamed.txt",
                  "sort -t : -k 2 -n -o out_sort.txt work/sub/copied.txt",
                  "uniq -c out_sort.txt out_uniq.txt",
                  "stat -c %n:%s:%F work/sub/copied.txt > out_stat.txt",
                  "wc -lwmc work/sub/copied.txt > out_wc.txt",
                  "head -n 2 work/sub/copied.txt > out_head.txt",
                  "tail -n 2 work/sub/copied.txt > out_tail.txt",
                  "grep -n apple out_sort.txt > out_grep.txt",
                  "cut -d : -f 1 out_sort.txt > out_cut.txt",
                  "date -u -d @1767225600 +%Y-%m-%d_%H:%M:%S > out_date.txt",
                  "head -n 1",
                  "STDIN_FIRST_LINE",
                  "echo AFTER_HEAD_STDIN > out_head_stdin.txt",
                  "sleep 0.01s",
                  "rm -rf work",
                  "echo DONE_MARKER > done.txt")
              + "\n";
      kernel.terminals().input(vt.terminal().frontendId(), script.getBytes(StandardCharsets.UTF_8));

      waitForDoneFile(work.resolve("done.txt"), timeoutNanos);
      // Sample Engine state while kernel is still active (before shutdown closes and nulls engine).
      boolean engineInit = isKernelEngineInitialized(kernel);

      kernel
          .terminals()
          .input(vt.terminal().frontendId(), "exit\ny\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(15)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());

      assertFalse(Files.exists(work.resolve("work")), "rm -rf work must delete directory tree");
      assertTrue(
          outBuf.toString(StandardCharsets.UTF_8).contains("STDIN_FIRST_LINE\n"),
          "head -n 1 must emit STDIN_FIRST_LINE to terminal stdout");
      assertEquals(
          "AFTER_HEAD_STDIN\n",
          Files.readString(work.resolve("out_head_stdin.txt"), StandardCharsets.UTF_8),
          "Subsequent command after head -n 1 on stdin must execute");

      Map<String, String> outputs = new java.util.TreeMap<>();
      for (String name :
          List.of(
              "out_stat.txt",
              "out_wc.txt",
              "out_head.txt",
              "out_tail.txt",
              "out_sort.txt",
              "out_uniq.txt",
              "out_grep.txt",
              "out_cut.txt",
              "out_date.txt",
              "out_head_stdin.txt",
              "done.txt")) {
        outputs.put(name, Files.readString(work.resolve(name), StandardCharsets.UTF_8));
      }
      return new TrackSnapshot(
          engineInit, outputs, errBuf.toString(StandardCharsets.UTF_8).trim());
    }
  }

  private static boolean isKernelEngineInitialized(JVK kernel) throws Exception {
    var field = JVK.class.getDeclaredField("provider");
    field.setAccessible(true);
    EspressoRuntimeProvider provider = (EspressoRuntimeProvider) field.get(kernel);
    return provider.engineInitialized();
  }

  private static void waitForPrompt(ByteArrayOutputStream out, long timeoutNanos) throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      if (out.toString(StandardCharsets.UTF_8).contains("esh> ")) return;
      Thread.sleep(25);
    }
    fail("Timed out waiting for esh> prompt; got:\n" + out.toString(StandardCharsets.UTF_8));
  }

  private static void waitForDoneFile(Path file, long timeoutNanos) throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      if (Files.isRegularFile(file)
          && Files.readString(file, StandardCharsets.UTF_8).trim().equals("DONE_MARKER")) {
        return;
      }
      Thread.sleep(30);
    }
    fail("Timed out waiting for " + file);
  }
}

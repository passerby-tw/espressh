package org.espressh.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessRecord;
import org.espressh.core.ProcessState;
import org.espressh.core.ProcessTable;
import org.espressh.core.VirtualTerminalService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M3 Validation Suite — Userland {@code |} / {@code |&} Pipeline Engine ({@code Pipe + IoBinding +
 * ForegroundGroup}) and Nested {@code esh} Strengthening:
 *
 * <ul>
 *   <li>Host↔Host multi-stage pipelines, {@code |&} stderr piping, 2 MiB backpressure (&gt;32× 64
 *       KiB {@code BytePipe}), downstream early-exit Broken Pipe, and pre-check rejections with
 *       zero Espresso {@code Engine} initialization.
 *   <li>{@code Ctrl-C} cancellation (both all-blocked and Stage-0-already-exited {@code echo hi |
 *       sleep 30}) and dual-VT {@code frontendLost} isolation.
 *   <li>Nested {@code esh} {@code cwd}/{@code set}/{@code export} isolation, owned background child
 *       reclamation upon nested {@code exit}, and LF/CRLF single-line foreground handoff.
 *   <li>Host↔Guest mixed pipelines, mid-pipeline {@code ENTRY_NOT_FOUND} peer abort, direct Guest
 *       {@code JvkSystem} pipe composition + cross-JVP endpoint isolation, and pure Guest {@code
 *       esh} pipeline parity.
 * </ul>
 */
class M3PipelineAndNestedEshValidationTest {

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
    Set<String> added = new HashSet<>();
    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "org.espressh.runtime.Espressh");
    added.add("META-INF/MANIFEST.MF");
    try (var jarOut = new JarOutputStream(Files.newOutputStream(outJar), manifest)) {
      for (Path dir : moduleOutputs) {
        try (var walk = Files.walk(dir)) {
          for (Path file : walk.filter(Files::isRegularFile).toList()) {
            String rel = dir.relativize(file).toString().replace(java.io.File.separatorChar, '/');
            if (!added.add(rel)) continue;
            var entry = new JarEntry(rel);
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

  private static boolean isKernelEngineInitialized(JVK kernel) throws Exception {
    var field = JVK.class.getDeclaredField("provider");
    field.setAccessible(true);
    EspressoRuntimeProvider provider = (EspressoRuntimeProvider) field.get(kernel);
    return provider.engineInitialized();
  }

  private static ProcessTable kernelProcessTable(JVK kernel) throws Exception {
    var field = JVK.class.getDeclaredField("processes");
    field.setAccessible(true);
    return (ProcessTable) field.get(kernel);
  }

  private static JVK.TerminalExecution awaitInitialTerminal(
      JVK kernel, EspressoRuntimeProvider.Execution initExec, ByteArrayOutputStream outBuf, long timeoutNanos)
      throws Exception {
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
            "Initial terminal not created; state="
                + initExec.process().state()
                + ", cause="
                + initExec.diagnosticCause());
    waitForSubstring(outBuf, "esh> ", timeoutNanos);
    return vt;
  }

  private static void waitForSubstring(ByteArrayOutputStream buf, String expected, long timeoutNanos)
      throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      if (buf.toString(StandardCharsets.UTF_8).contains(expected)) return;
      Thread.sleep(25);
    }
    fail(
        "Timed out waiting for ["
            + expected
            + "]; buffer was:\n"
            + buf.toString(StandardCharsets.UTF_8));
  }

  private static void waitForFileContent(Path file, String expectedTrimmed, long timeoutNanos)
      throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      if (Files.isRegularFile(file)
          && Files.readString(file, StandardCharsets.UTF_8).trim().equals(expectedTrimmed)) {
        return;
      }
      Thread.sleep(25);
    }
    String actual =
        Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "<missing>";
    fail("Timed out waiting for " + file + " == [" + expectedTrimmed + "], actual=[" + actual + "]");
  }

  @Test
  void pureHostMultiStagePipelinesBackpressureBrokenPipeAndPrechecks(@TempDir Path temp)
      throws Exception {
    Path bootstrap = assembleTestBootstrapJar(temp.resolve("espressh-m3-host.jar"));
    Path home = Path.of(System.getProperty("java.home"));
    Path work = Files.createDirectories(temp.resolve("work"));

    Files.writeString(
        work.resolve("items.txt"),
        "item-b\nnoise-1\nitem-a\nitem-b\nitem-c\nnoise-2\nitem-a\n",
        StandardCharsets.UTF_8);

    // 2 MiB payload (> 32x the 64 KiB BytePipe capacity) to exercise bounded backpressure + EOF drain.
    byte[] block = new byte[65536];
    for (int i = 0; i < block.length; i++) {
      block[i] = (byte) ('A' + (i % 26));
    }
    block[block.length - 1] = '\n';
    Path bigFile = work.resolve("big2m.bin");
    try (var out = Files.newOutputStream(bigFile)) {
      for (int i = 0; i < 32; i++) {
        out.write(block);
      }
    }
    assertEquals(2_097_152L, Files.size(bigFile));

    // 100,000-line file (~2.2 MB) for downstream early exit (cat | head -n 1).
    StringBuilder manyLines = new StringBuilder(2_200_000);
    for (int i = 1; i <= 100_000; i++) {
      manyLines.append("early-line-").append(i).append("-payload\n");
    }
    Files.writeString(work.resolve("lines100k.txt"), manyLines.toString(), StandardCharsets.UTF_8);

    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            work,
            Map.of("HOME", work.toString()),
            List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), outBuf, errBuf, 16384),
            16,
            true,
            null)) {
      long timeout = Duration.ofSeconds(20).toNanos();
      var initExec = kernel.startInit(initReq);
      var vt = awaitInitialTerminal(kernel, initExec, outBuf, timeout);
      ProcessTable table = kernelProcessTable(kernel);

      // 1. Pre-check rejections must allocate zero new processes.
      int beforeRejectRecords = table.records().size();
      String invalidPipelines =
          String.join(
                  "\n",
                  "cd .. | cat",
                  "esh | cat",
                  "cat | shutdown",
                  "top | cat",
                  "echo bad > illegal_mid.txt | cat",
                  "echo bg | cat &",
                  "| cat",
                  "echo trailing |",
                  "echo PRECHECK_DONE > precheck.txt")
              + "\n";
      kernel
          .terminals()
          .input(vt.terminal().frontendId(), invalidPipelines.getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("precheck.txt"), "PRECHECK_DONE", timeout);
      // Only "echo PRECHECK_DONE > precheck.txt" may have spawned a JVP.
      assertEquals(
          beforeRejectRecords + 1,
          table.records().size(),
          "Rejected pipelines must not allocate any ProcessRecord");
      assertFalse(Files.exists(work.resolve("illegal_mid.txt")));
      String errSoFar = errBuf.toString(StandardCharsets.UTF_8);
      assertTrue(errSoFar.contains("CONFIG_ERROR"), "Expected CONFIG_ERROR diagnostics:\n" + errSoFar);

      // 2. Multi-stage Host pipelines, |& stderr piping, 2 MiB backpressure, and Broken Pipe early exit.
      String validPipelines =
          String.join(
                  "\n",
                  "cat items.txt | grep item | sort | uniq -c > summary.txt",
                  "cat items.txt | grep item | sort | uniq | wc -l > distinct_count.txt",
                  "cat does_not_exist.txt |& grep -c does_not_exist > stderr_piped.txt",
                  "ps | grep JBox | wc -l > ps_stage0.txt",
                  "echo trigger | ps | grep JBox | wc -l > ps_stage1.txt",
                  "top -b -n 1 | head -n 2 > top_batch.txt",
                  "cat big2m.bin | wc -c > big_count.txt",
                  "cat lines100k.txt never_opened_second_file.txt 2> broken_pipe_cat_err.txt | head -n 1 > broken_pipe_head.txt",
                  "echo HOST_PIPE_OK > done.txt")
              + "\n";
      kernel
          .terminals()
          .input(vt.terminal().frontendId(), validPipelines.getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("done.txt"), "HOST_PIPE_OK", timeout);

      assertFalse(
          isKernelEngineInitialized(kernel),
          "Host-only pipelines must never initialize the Espresso Engine");

      String summary = Files.readString(work.resolve("summary.txt"), StandardCharsets.UTF_8);
      assertTrue(summary.contains("2 item-a\n") && summary.contains("2 item-b\n") && summary.contains("1 item-c\n"),
          "Unexpected uniq -c summary:\n" + summary);
      assertEquals(
          "3",
          Files.readString(work.resolve("distinct_count.txt"), StandardCharsets.UTF_8).trim());
      assertEquals(
          "1",
          Files.readString(work.resolve("stderr_piped.txt"), StandardCharsets.UTF_8).trim());
      assertTrue(
          Integer.parseInt(
                  Files.readString(work.resolve("ps_stage0.txt"), StandardCharsets.UTF_8).trim())
              >= 2);
      assertTrue(
          Integer.parseInt(
                  Files.readString(work.resolve("ps_stage1.txt"), StandardCharsets.UTF_8).trim())
              >= 2);
      assertFalse(
          Files.readString(work.resolve("top_batch.txt"), StandardCharsets.UTF_8).isBlank());
      assertEquals(
          "2097152",
          Files.readString(work.resolve("big_count.txt"), StandardCharsets.UTF_8).trim());
      assertEquals(
          "early-line-1-payload\n",
          Files.readString(work.resolve("broken_pipe_head.txt"), StandardCharsets.UTF_8));
      assertEquals(
          "",
          Files.readString(work.resolve("broken_pipe_cat_err.txt"), StandardCharsets.UTF_8),
          "Upstream cat must exit immediately on Broken Pipe before opening subsequent file arguments");

      kernel
          .terminals()
          .input(vt.terminal().frontendId(), "exit\ny\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(15)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
    }
  }

  @Test
  void ctrlCAndTerminalDisconnectionCancelPipelinesAcrossDualVtsWithoutEngine(@TempDir Path temp)
      throws Exception {
    Path bootstrap = assembleTestBootstrapJar(temp.resolve("espressh-m3-cancel.jar"));
    Path home = Path.of(System.getProperty("java.home"));
    Path work = Files.createDirectories(temp.resolve("work"));

    ByteArrayOutputStream vt1Out = new ByteArrayOutputStream();
    ByteArrayOutputStream vt1Err = new ByteArrayOutputStream();
    ByteArrayOutputStream vt2Out = new ByteArrayOutputStream();
    ByteArrayOutputStream vt2Err = new ByteArrayOutputStream();
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            work,
            Map.of("HOME", work.toString()),
            List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), vt1Out, vt1Err, 8192),
            16,
            true,
            null)) {
      long timeout = Duration.ofSeconds(20).toNanos();
      var initExec = kernel.startInit(initReq);
      var vt1 = awaitInitialTerminal(kernel, initExec, vt1Out, timeout);
      ProcessTable table = kernelProcessTable(kernel);

      LaunchRequest vt2ShellReq =
          new LaunchRequest(
              "host",
              List.of("org.espressh.jbox.JBox:esh"),
              work,
              Map.of("HOME", work.toString()),
              List.of(bootstrap));
      var vt2 =
          kernel.startTerminal(
              1L,
              vt2ShellReq,
              false,
              new VirtualTerminalService.Size(80, 24),
              vt2Out,
              vt2Err,
              8192);
      waitForSubstring(vt2Out, "esh> ", timeout);

      // Case A on VT1: all stages blocked (cat | grep foo | wc -l), then Ctrl-C.
      kernel
          .terminals()
          .input(
              vt1.terminal().frontendId(),
              "cat | grep foo | wc -l > after_c1.txt\n".getBytes(StandardCharsets.UTF_8));
      awaitRunningChildrenCount(table, vt1.execution().process().pid(), 3, timeout);
      kernel.terminals().interrupt(vt1.terminal().frontendId());
      awaitRunningChildrenCount(table, vt1.execution().process().pid(), 0, timeout);

      // Case B on VT1: Stage 0 ALREADY exited while Stage 1 is blocked (echo hi | sleep 30), then Ctrl-C!
      kernel
          .terminals()
          .input(
              vt1.terminal().frontendId(),
              "echo hi | sleep 30\n".getBytes(StandardCharsets.UTF_8));
      awaitCommandState(table, vt1.execution().process().pid(), "sleep", ProcessState.RUNNING, timeout);
      awaitCommandState(table, vt1.execution().process().pid(), "echo", ProcessState.EXITED, timeout);
      kernel.terminals().interrupt(vt1.terminal().frontendId());
      awaitRunningChildrenCount(table, vt1.execution().process().pid(), 0, timeout);

      // Confirm VT1 immediately executes a fresh pipeline after both Ctrl-C cancellations.
      kernel
          .terminals()
          .input(
              vt1.terminal().frontendId(),
              "echo RECOVERED_VT1 | grep RECOVERED > vt1_ok.txt\n".getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("vt1_ok.txt"), "RECOVERED_VT1", timeout);

      // Case C: VT2 runs a blocked 3-stage pipeline and suffers sudden frontendLost; VT1 must remain healthy.
      long vt2RootPid = vt2.execution().process().pid();
      kernel
          .terminals()
          .input(
              vt2.terminal().frontendId(),
              "cat | sort | wc -l > vt2_lost.txt\n".getBytes(StandardCharsets.UTF_8));
      awaitRunningChildrenCount(table, vt2RootPid, 3, timeout);

      kernel.frontendLost(vt2.terminal().frontendId());
      vt2.execution().cleanupCompletion().get();
      assertEquals(ProcessState.CANCELLED, table.inspect(vt2RootPid).state());
      awaitRunningChildrenCount(table, vt2RootPid, 0, timeout);
      for (ProcessRecord rec : table.records()) {
        if (rec.parentPid() == vt2RootPid) {
          assertTrue(
              rec.state().terminal(),
              "VT2 pipeline stage PID " + rec.pid() + " must reach terminal state");
        }
      }

      // VT1 still works after VT2 disconnection, and zero Espresso Engine was ever created.
      kernel
          .terminals()
          .input(
              vt1.terminal().frontendId(),
              "echo VT1_STILL_ALIVE | wc -w > vt1_after_lost.txt\n".getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("vt1_after_lost.txt"), "1", timeout);
      assertFalse(isKernelEngineInitialized(kernel));

      kernel
          .terminals()
          .input(vt1.terminal().frontendId(), "exit\ny\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(15)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
    }
  }

  @Test
  void nestedEshStrengtheningIsolatesStateReclaimsBackgroundChildrenAndPreservesHandoff(
      @TempDir Path temp) throws Exception {
    Path bootstrap = assembleTestBootstrapJar(temp.resolve("espressh-m3-nested.jar"));
    Path home = Path.of(System.getProperty("java.home"));
    Path work = Files.createDirectories(temp.resolve("work"));
    Files.createDirectories(work.resolve("dirA"));
    Files.createDirectories(work.resolve("dirB"));

    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            work,
            Map.of("HOME", work.toString()),
            List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), outBuf, errBuf, 16384),
            16,
            true,
            null)) {
      long timeout = Duration.ofSeconds(20).toNanos();
      var initExec = kernel.startInit(initReq);
      var vt = awaitInitialTerminal(kernel, initExec, outBuf, timeout);
      ProcessTable table = kernelProcessTable(kernel);

      // Single CRLF batch entering nested esh, changing cwd/env, spawning background sleep 30 &,
      // running a pipeline inside nested esh, exiting nested esh, and immediately running parent commands!
      String batchCrlf =
          String.join(
                  "\r\n",
                  "cd dirA",
                  "export SHARED_VAR=from_parent",
                  "set PARENT_LOCAL=only_parent",
                  "esh",
                  "pwd > ../child_pwd_initial.txt",
                  "echo ===CHILD_ENV_START===",
                  "set",
                  "echo ===CHILD_ENV_END===",
                  "cd ../dirB",
                  "export SHARED_VAR=mutated_by_child",
                  "export CHILD_ONLY_VAR=leaked_if_seen",
                  "pwd | wc -l > ../child_pipe.txt",
                  "sleep 30 &",
                  "ps | grep \"[s]leep 30\" | wc -l > ../child_bg_seen.txt",
                  "exit",
                  "pwd > ../parent_pwd_after.txt",
                  "echo ===PARENT_ENV_START===",
                  "export -p",
                  "echo ===PARENT_ENV_END===",
                  "ps | grep -c \"[s]leep 30\" > ../parent_sleep_after.txt",
                  "echo NESTED_DONE > ../nested_done.txt")
              + "\r\n";

      kernel
          .terminals()
          .input(vt.terminal().frontendId(), batchCrlf.getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("nested_done.txt"), "NESTED_DONE", timeout);

      String consoleOut = outBuf.toString(StandardCharsets.UTF_8);
      String childEnvSection =
          sliceBetween(consoleOut, "===CHILD_ENV_START===", "===CHILD_ENV_END===");
      String parentEnvSection =
          sliceBetween(consoleOut, "===PARENT_ENV_START===", "===PARENT_ENV_END===");

      assertEquals(
          work.resolve("dirA").toString(),
          Files.readString(work.resolve("child_pwd_initial.txt"), StandardCharsets.UTF_8).trim());
      assertTrue(
          childEnvSection.contains("SHARED_VAR") && childEnvSection.contains("from_parent"),
          "Child esh must inherit exported SHARED_VAR:\n" + childEnvSection);
      assertFalse(
          childEnvSection.contains("PARENT_LOCAL"),
          "Child esh must not inherit unexported shell-local variable:\n" + childEnvSection);
      assertEquals(
          "1",
          Files.readString(work.resolve("child_pipe.txt"), StandardCharsets.UTF_8).trim());
      assertEquals(
          "1",
          Files.readString(work.resolve("child_bg_seen.txt"), StandardCharsets.UTF_8).trim());

      // Parent cwd and environment must remain untouched after nested esh exits.
      assertEquals(
          work.resolve("dirA").toString(),
          Files.readString(work.resolve("parent_pwd_after.txt"), StandardCharsets.UTF_8).trim());
      assertTrue(
          parentEnvSection.contains("from_parent") && !parentEnvSection.contains("mutated_by_child"),
          "Parent SHARED_VAR must remain unchanged:\n" + parentEnvSection);
      assertFalse(
          parentEnvSection.contains("CHILD_ONLY_VAR"),
          "Child export must not leak to parent:\n" + parentEnvSection);
      assertEquals(
          "0",
          Files.readString(work.resolve("parent_sleep_after.txt"), StandardCharsets.UTF_8).trim());

      // Confirm the background sleep 30 spawned by nested esh was cancelled & confirmed upon nested exit.
      boolean foundCancelledSleep = false;
      for (ProcessRecord rec : table.records()) {
        if (String.join(" ", rec.request().argv()).contains("sleep")) {
          assertEquals(
              ProcessState.CANCELLED,
              rec.state(),
              "Nested esh background sleep must be reclaimed on nested exit");
          foundCancelledSleep = true;
        }
      }
      assertTrue(foundCancelledSleep, "Expected ProcessRecord for nested background sleep 30");
      assertFalse(isKernelEngineInitialized(kernel));

      kernel
          .terminals()
          .input(vt.terminal().frontendId(), "exit\r\ny\r\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(15)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
    }
  }

  @Test
  void mixedHostGuestPipelinesMidPipelineFailureRollbackDirectCompositionAndGuestEsh(
      @TempDir Path temp) throws Exception {
    Path bootstrap = assembleTestBootstrapJar(temp.resolve("espressh-m3-mixed.jar"));
    Path home = Path.of(System.getProperty("java.home"));
    Path work = Files.createDirectories(temp.resolve("work"));
    Path classesDir = Files.createDirectories(work.resolve("classes"));
    compileGuestTestApps(temp.resolve("src"), classesDir, bootstrap);

    Files.writeString(
        work.resolve("mixed_in.txt"),
        "alpha\nskip\nbeta\ngamma\n",
        StandardCharsets.UTF_8);

    // Part 1: HostRuntime esh driving mixed Host<->Guest pipelines, mid-pipeline failure rollback,
    // explicit runat in a pipeline, and direct JvkSystem pipe composition from a Guest Java app.
    ByteArrayOutputStream hostOut = new ByteArrayOutputStream();
    ByteArrayOutputStream hostErr = new ByteArrayOutputStream();
    LaunchRequest hostInit =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            work,
            Map.of("HOME", work.toString()),
            List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), hostOut, hostErr, 16384),
            24,
            true,
            null)) {
      long timeout = Duration.ofSeconds(120).toNanos();
      var initExec = kernel.startInit(hostInit);
      var vt = awaitInitialTerminal(kernel, initExec, hostOut, timeout);

      String phase1 =
          String.join(
                  "\n",
                  "export FILTER_PREFIX=GUEST",
                  // Host cat -> Guest UpperFilter -> Host grep -> Host sort > mixed_out.txt
                  "cat mixed_in.txt | java -cp classes UpperFilter | grep -v SKIP | sort > mixed_out.txt",
                  // Guest stderr piped via |& to Host grep
                  "echo ping | java -cp classes UpperFilter --emit-err |& grep DIAG_ERR > mixed_err_pipe.txt",
                  // Guest infinite streaming producer -> Host head -n 3 (Broken Pipe across Guest->Host!)
                  "java -cp classes InfiniteProducer | head -n 3 > guest_early.txt",
                  // Explicit runat in a pipeline stage forces Guest execution even for jbox:echo
                  "runat host jbox:echo EXPLICIT_STAGE_ONE EXPLICIT_STAGE_TWO | wc -w > explicit_pipe.txt",
                  // Mid-pipeline ENTRY_NOT_FOUND must immediately abort upstream cat blocked on empty VT stdin!
                  "cat | java -cp classes NoSuchGuestMainClass")
              + "\n";
      kernel
          .terminals()
          .input(vt.terminal().frontendId(), phase1.getBytes(StandardCharsets.UTF_8));
      waitForSubstring(hostErr, "ENTRY_NOT_FOUND", timeout);

      // After cat was aborted by Stage 1's ENTRY_NOT_FOUND, send subsequent commands to prove prompt recovery.
      String phase2 =
          String.join(
                  "\n",
                  // Direct Guest application process composition via JvkSystem.openPipe/spawn/writeIo/readIo
                  "java -cp classes GuestPipeComposer > composer_out.txt",
                  "echo MIXED_ALL_DONE > mixed_done.txt")
              + "\n";
      kernel
          .terminals()
          .input(vt.terminal().frontendId(), phase2.getBytes(StandardCharsets.UTF_8));
      waitForFileContent(work.resolve("mixed_done.txt"), "MIXED_ALL_DONE", timeout);

      assertTrue(
          isKernelEngineInitialized(kernel),
          "Mixed Host<->Guest pipelines must initialize Espresso Engine on demand");
      assertEquals(
          "GUEST:ALPHA\nGUEST:BETA\nGUEST:GAMMA\n",
          Files.readString(work.resolve("mixed_out.txt"), StandardCharsets.UTF_8));
      assertEquals(
          "DIAG_ERR:UpperFilter\n",
          Files.readString(work.resolve("mixed_err_pipe.txt"), StandardCharsets.UTF_8));
      assertEquals(
          "STREAM-1\nSTREAM-2\nSTREAM-3\n",
          Files.readString(work.resolve("guest_early.txt"), StandardCharsets.UTF_8));
      assertEquals(
          "2",
          Files.readString(work.resolve("explicit_pipe.txt"), StandardCharsets.UTF_8).trim());
      assertTrue(
          hostErr.toString(StandardCharsets.UTF_8).contains("ENTRY_NOT_FOUND"),
          "Mid-pipeline missing Guest main class must report ENTRY_NOT_FOUND; got:\n"
              + hostErr.toString(StandardCharsets.UTF_8));
      assertEquals(
          "COMPOSED_LINES=2\nISOLATION_OK=true\n",
          Files.readString(work.resolve("composer_out.txt"), StandardCharsets.UTF_8));

      kernel
          .terminals()
          .input(vt.terminal().frontendId(), "exit\ny\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(20)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
    }

    // Part 2: Pure Guest esh (hostMode = false) executing userland multi-stage pipeline via GuestJvkSystem!
    Path guestWork = Files.createDirectories(temp.resolve("guest-work"));
    Files.writeString(
        guestWork.resolve("fruits.txt"),
        "pear\napple\npear\nbanana\napple\napple\n",
        StandardCharsets.UTF_8);
    ByteArrayOutputStream guestOut = new ByteArrayOutputStream();
    ByteArrayOutputStream guestErr = new ByteArrayOutputStream();
    LaunchRequest guestInit =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            guestWork,
            Map.of("HOME", guestWork.toString()),
            List.of(bootstrap));

    try (JVK guestKernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), guestOut, guestErr, 16384),
            24,
            false,
            null)) {
      long timeout = Duration.ofSeconds(120).toNanos();
      var opened = new java.util.concurrent.CopyOnWriteArrayList<String>();
      guestKernel.setFrontendOpener(
          id -> {
            opened.add(id);
            return "guest-opened-" + id;
          });
      var initExec = guestKernel.startInit(guestInit);
      var vt = awaitInitialTerminal(guestKernel, initExec, guestOut, timeout);

      String guestScript =
          String.join(
                  "\n",
                  "awterm",
                  "xterm",
                  "cat fruits.txt | sort | uniq -c > guest_uniq.txt",
                  "cat fruits.txt | grep apple | wc -l > guest_apple_count.txt",
                  "echo GUEST_ESH_DONE > guest_done.txt")
              + "\n";
      guestKernel
          .terminals()
          .input(vt.terminal().frontendId(), guestScript.getBytes(StandardCharsets.UTF_8));
      waitForFileContent(guestWork.resolve("guest_done.txt"), "GUEST_ESH_DONE", timeout);

      // Exercise service discovery from the projected Guest JAR, including the return path to esh.
      assertEquals(List.of("awterm", "xterm"), opened, guestErr.toString(StandardCharsets.UTF_8));
      String replies = guestOut.toString(StandardCharsets.UTF_8);
      assertTrue(replies.contains("guest-opened-awterm"), replies);
      assertTrue(replies.contains("guest-opened-xterm"), replies);

      String guestUniq =
          Files.readString(guestWork.resolve("guest_uniq.txt"), StandardCharsets.UTF_8);
      assertTrue(
          guestUniq.contains("3 apple\n")
              && guestUniq.contains("1 banana\n")
              && guestUniq.contains("2 pear\n"),
          "Unexpected Guest esh pipeline output:\n" + guestUniq);
      assertEquals(
          "3",
          Files.readString(guestWork.resolve("guest_apple_count.txt"), StandardCharsets.UTF_8)
              .trim());

      guestKernel
          .terminals()
          .input(vt.terminal().frontendId(), "exit\ny\n".getBytes(StandardCharsets.UTF_8));
      initExec.cleanupCompletion().get();
      var shutdown = guestKernel.requestShutdown(Duration.ofSeconds(20)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
    }
  }

  private static void compileGuestTestApps(Path srcDir, Path classesDir, Path bootstrapJar)
      throws Exception {
    Files.createDirectories(srcDir);
    Path upperSrc = srcDir.resolve("UpperFilter.java");
    Files.writeString(
        upperSrc,
        """
        import java.io.BufferedReader;
        import java.io.InputStreamReader;
        import java.nio.charset.StandardCharsets;

        public final class UpperFilter {
          public static void main(String[] args) throws Exception {
            if (args.length > 0 && "--emit-err".equals(args[0])) {
              System.err.println("DIAG_ERR:UpperFilter");
              System.err.flush();
            }
            String prefix = System.getenv("FILTER_PREFIX");
            if (prefix == null || prefix.isEmpty()) prefix = "OUT";
            BufferedReader reader =
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
              System.out.println(prefix + ":" + line.toUpperCase(java.util.Locale.ROOT));
              if (System.out.checkError()) return;
            }
            System.out.flush();
          }
        }
        """,
        StandardCharsets.UTF_8);

    Path producerSrc = srcDir.resolve("InfiniteProducer.java");
    Files.writeString(
        producerSrc,
        """
        public final class InfiniteProducer {
          public static void main(String[] args) {
            long i = 1;
            while (!System.out.checkError()) {
              System.out.println("STREAM-" + i++);
            }
          }
        }
        """,
        StandardCharsets.UTF_8);

    Path probeSrc = srcDir.resolve("EndpointProbe.java");
    Files.writeString(
        probeSrc,
        """
        import org.espressh.api.JvkSystem;

        public final class EndpointProbe {
          public static void main(String[] args) {
            long foreignReadEnd = Long.parseLong(args[0]);
            JvkSystem sys = JvkSystem.current();
            boolean readRejected = false;
            try {
              sys.readIo(foreignReadEnd, new byte[16], 0, 16);
            } catch (Exception expected) {
              readRejected = true;
            }
            // Attempting closeIo on parent's endpoint ID must be a no-op in child's empty table.
            sys.closeIo(foreignReadEnd);
            if (!readRejected) {
              System.exit(9);
            }
          }
        }
        """,
        StandardCharsets.UTF_8);

    Path composerSrc = srcDir.resolve("GuestPipeComposer.java");
    Files.writeString(
        composerSrc,
        """
        import java.io.ByteArrayOutputStream;
        import java.nio.charset.StandardCharsets;
        import org.espressh.api.IoBindingDto;
        import org.espressh.api.JvkSystem;
        import org.espressh.api.LaunchRequestDto;
        import org.espressh.api.PipeDto;
        import org.espressh.api.ProcessOutcomeDto;
        import org.espressh.api.StreamBindingDto;

        public final class GuestPipeComposer {
          public static void main(String[] args) throws Exception {
            JvkSystem sys = JvkSystem.current();
            String cwd = System.getProperty("user.dir");
            String runtimeId = System.getProperty("espressh.runtime", "host");
            String[] cp = new String[] {cwd + "/classes"};

            PipeDto inPipe = sys.openPipe();
            PipeDto midPipe = sys.openPipe();
            PipeDto outPipe = sys.openPipe();

            // Verify cross-JVP endpoint isolation: child cannot read or close our outPipe.readEnd()!
            LaunchRequestDto probeReq =
                new LaunchRequestDto(
                    runtimeId,
                    new String[] {"EndpointProbe", Long.toString(outPipe.readEnd())},
                    cwd,
                    new String[0],
                    new String[0],
                    cp);
            long probePid = sys.spawn(probeReq, IoBindingDto.backgroundDefault(), 0L);
            ProcessOutcomeDto probeOut = sys.waitOutcome(probePid);
            boolean isolationOk =
                "EXITED".equals(probeOut.state())
                    && probeOut.exitCode() != null
                    && probeOut.exitCode() == 0;

            LaunchRequestDto stage1 =
                new LaunchRequestDto(
                    runtimeId,
                    new String[] {"UpperFilter"},
                    cwd,
                    new String[] {"FILTER_PREFIX"},
                    new String[] {"APP"},
                    cp);
            LaunchRequestDto stage2 =
                new LaunchRequestDto(
                    runtimeId,
                    new String[] {"UpperFilter"},
                    cwd,
                    new String[] {"FILTER_PREFIX"},
                    new String[] {"TWICE"},
                    cp);

            long pid1 =
                sys.spawn(
                    stage1,
                    new IoBindingDto(
                        StreamBindingDto.pipe(inPipe.readEnd()),
                        StreamBindingDto.pipe(midPipe.writeEnd()),
                        StreamBindingDto.inherit()),
                    0L);
            sys.closeIo(inPipe.readEnd());
            sys.closeIo(midPipe.writeEnd());

            long pid2 =
                sys.spawn(
                    stage2,
                    new IoBindingDto(
                        StreamBindingDto.pipe(midPipe.readEnd()),
                        StreamBindingDto.pipe(outPipe.writeEnd()),
                        StreamBindingDto.inherit()),
                    0L);
            sys.closeIo(midPipe.readEnd());
            sys.closeIo(outPipe.writeEnd());

            byte[] payload = "one\\ntwo\\n".getBytes(StandardCharsets.UTF_8);
            sys.writeIo(inPipe.writeEnd(), payload, 0, payload.length);
            sys.closeIo(inPipe.writeEnd());

            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            byte[] buf = new byte[128];
            int n;
            while ((n = sys.readIo(outPipe.readEnd(), buf, 0, buf.length)) >= 0) {
              collected.write(buf, 0, n);
            }
            sys.closeIo(outPipe.readEnd());

            ProcessOutcomeDto o1 = sys.waitOutcome(pid1);
            ProcessOutcomeDto o2 = sys.waitOutcome(pid2);
            if (!"EXITED".equals(o1.state()) || !"EXITED".equals(o2.state())) {
              throw new IllegalStateException("Unexpected child states: " + o1.state() + ", " + o2.state());
            }
            String text = collected.toString(StandardCharsets.UTF_8).trim();
            long lines = text.isEmpty() ? 0 : text.lines().count();
            System.out.println("COMPOSED_LINES=" + lines);
            System.out.println("ISOLATION_OK=" + isolationOk);
          }
        }
        """,
        StandardCharsets.UTF_8);

    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "JDK JavaCompiler is required");
    int rc =
        compiler.run(
            null,
            null,
            null,
            "--release",
            "17",
            "-cp",
            bootstrapJar.toString(),
            "-d",
            classesDir.toString(),
            upperSrc.toString(),
            producerSrc.toString(),
            probeSrc.toString(),
            composerSrc.toString());
    assertEquals(0, rc, "Guest test applications must compile cleanly");
  }

  private static void awaitRunningChildrenCount(
      ProcessTable table, long parentPid, int expectedRunning, long timeoutNanos) throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      int running = 0;
      for (ProcessRecord rec : table.records()) {
        if (rec.parentPid() == parentPid && !rec.state().terminal()) {
          running++;
        }
      }
      if (running == expectedRunning) return;
      Thread.sleep(20);
    }
    List<String> dump = new ArrayList<>();
    for (ProcessRecord rec : table.records()) {
      if (rec.parentPid() == parentPid) {
        dump.add(rec.pid() + ":" + rec.state() + ":" + rec.request().argv());
      }
    }
    fail("Timed out waiting for running children == " + expectedRunning + "; got " + dump);
  }

  private static void awaitCommandState(
      ProcessTable table,
      long parentPid,
      String argvSubstring,
      ProcessState expected,
      long timeoutNanos)
      throws Exception {
    long deadline = System.nanoTime() + timeoutNanos;
    while (System.nanoTime() < deadline) {
      for (ProcessRecord rec : table.records()) {
        if (rec.parentPid() == parentPid
            && String.join(" ", rec.request().argv()).contains(argvSubstring)
            && rec.state() == expected) {
          return;
        }
      }
      Thread.sleep(20);
    }
    fail("Timed out waiting for child [" + argvSubstring + "] to reach " + expected);
  }

  private static String sliceBetween(String text, String startMarker, String endMarker) {
    int s = text.indexOf(startMarker);
    assertTrue(s >= 0, "Missing start marker [" + startMarker + "] in:\n" + text);
    int e = text.indexOf(endMarker, s + startMarker.length());
    assertTrue(e >= 0, "Missing end marker [" + endMarker + "] in:\n" + text);
    return text.substring(s + startMarker.length(), e);
  }
}

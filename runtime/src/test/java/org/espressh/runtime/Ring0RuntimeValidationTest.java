package org.espressh.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.espressh.core.ProcessRecord;
import org.espressh.core.ProcessState;
import org.espressh.core.ProcessTable;
import org.espressh.core.VirtualTerminalService;
import org.espressh.jbox.JBox;
import org.espressh.jbox.LineEditor;
import org.espressh.jbox.LineEditorProvider;
import org.espressh.jbox.ShellLineEditor;
import org.espressh.jbox.coreutils.Cat;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.coreutils.Cp;
import org.espressh.jbox.coreutils.Cut;
import org.espressh.jbox.coreutils.DateCmd;
import org.espressh.jbox.coreutils.Grep;
import org.espressh.jbox.coreutils.Head;
import org.espressh.jbox.coreutils.Listing;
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
import org.espressh.jline.JlineLineEditorProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M1 §2.2 & §7.3 Ring 0 Runtime Validation Harness covering {@code jbox}, {@code HostRuntime}, and
 * optional {@code jvk-mod-jline}.
 */
class Ring0RuntimeValidationTest {
  private static final class CaptureStream extends ByteArrayOutputStream {
    synchronized String text() {
      return toString(StandardCharsets.UTF_8);
    }

    synchronized void clear() {
      reset();
    }
  }

  private static final class NonCloseableProbeInput extends InputStream {
    private final ByteArrayInputStream delegate;
    final AtomicBoolean closeAttempted = new AtomicBoolean();

    NonCloseableProbeInput(String content) {
      this.delegate = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public int read() {
      return delegate.read();
    }

    @Override
    public int read(byte[] b, int off, int len) {
      return delegate.read(b, off, len);
    }

    @Override
    public int available() {
      return delegate.available();
    }

    @Override
    public void close() {
      closeAttempted.set(true);
      throw new AssertionError("Borrowed InputStream must never be closed by Ring 0 tool/editor");
    }
  }

  private static final class NonCloseableProbeOutput extends OutputStream {
    final ByteArrayOutputStream delegate = new ByteArrayOutputStream();
    final AtomicBoolean closeAttempted = new AtomicBoolean();

    @Override
    public void write(int b) {
      delegate.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) {
      delegate.write(b, off, len);
    }

    @Override
    public void close() {
      closeAttempted.set(true);
      throw new AssertionError("Borrowed OutputStream must never be closed by Ring 0 tool/editor");
    }
  }

  private static Path resolveBootstrapPath() {
    Path cwd = Path.of("").toAbsolutePath();
    Path repoRoot = Files.exists(cwd.resolve("jbox")) ? cwd : cwd.getParent();
    Path classes = repoRoot.resolve("runtime/target/classes");
    assertTrue(Files.exists(classes), "Expected runtime/target/classes at " + classes);
    return classes;
  }

  private static void waitForFile(Path file, String expectedTrimmed) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (Files.isRegularFile(file)) {
        String actual = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (actual.equals(expectedTrimmed)) return;
      }
      Thread.sleep(20);
    }
    String found =
        Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "<missing>";
    fail("Timed out waiting for " + file + " == [" + expectedTrimmed + "], found: [" + found + "]");
  }

  private static void waitForText(CaptureStream stream, String needle) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (System.nanoTime() < deadline) {
      if (stream.text().contains(needle)) return;
      Thread.sleep(20);
    }
    fail("Timed out waiting for [" + needle + "]; got:\n" + stream.text());
  }

  @Test
  void borrowedStreamsRemainOpenAcrossAllCoreutilsAndEditors(@TempDir Path temp) throws Exception {
    Path sample = temp.resolve("sample.txt");
    Files.writeString(sample, "beta:2\nalpha:1\nalpha:1\ngamma:3\n", StandardCharsets.UTF_8);

    // 1. All 17 pure-Java coreutils on unshielded probe streams (normal + error paths)
    NonCloseableProbeInput in1 =
        new NonCloseableProbeInput("stdin-b:2\nstdin-a:1\nstdin-a:1\n");
    NonCloseableProbeOutput out1 = new NonCloseableProbeOutput();
    NonCloseableProbeOutput err1 = new NonCloseableProbeOutput();
    PrintStream psOut = new PrintStream(out1, false, StandardCharsets.UTF_8);
    PrintStream psErr = new PrintStream(err1, false, StandardCharsets.UTF_8);

    assertEquals(0, Cat.run(temp, new String[] {"-", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Cat.run(temp, new String[] {"no_such_file.txt"}, in1, psOut, psErr));
    assertEquals(0, Listing.run(temp, new String[] {"-l"}, psOut, psErr));
    assertEquals(1, Listing.run(temp, new String[] {"missing_dir"}, psOut, psErr));

    assertEquals(0, Wc.run(temp, new String[] {"-lwm", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Wc.run(temp, new String[] {"missing.txt"}, in1, psOut, psErr));
    assertEquals(0, Head.run(temp, new String[] {"-n", "2", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Head.run(temp, new String[] {"missing.txt"}, in1, psOut, psErr));
    assertEquals(0, Tail.run(temp, new String[] {"-n", "2", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Tail.run(temp, new String[] {"missing.txt"}, in1, psOut, psErr));
    assertEquals(0, Sort.run(temp, new String[] {"-u", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Sort.run(temp, new String[] {"missing.txt"}, in1, psOut, psErr));
    assertEquals(0, DateCmd.run(temp, new String[] {"-u", "-d", "@0", "+%F"}, psOut, psErr));
    assertEquals(1, DateCmd.run(temp, new String[] {"-r", "missing.txt"}, psOut, psErr));
    assertEquals(0, Sleep.run(new String[] {"0"}, psErr));
    assertEquals(2, Sleep.run(new String[] {"-1"}, psErr));

    assertEquals(0, Mkdir.run(temp, new String[] {"-p", "d1/sub"}, psErr));
    assertEquals(0, Touch.run(temp, new String[] {"d1/a.txt"}, psErr));
    assertEquals(0, Cp.run(temp, new String[] {"d1/a.txt", "d1/b.txt"}, psErr));
    assertEquals(0, Mv.run(temp, new String[] {"d1/b.txt", "d1/c.txt"}, psErr));
    assertEquals(0, Stat.run(temp, new String[] {"d1/c.txt"}, psOut, psErr));
    assertEquals(1, Stat.run(temp, new String[] {"missing.txt"}, psOut, psErr));
    assertEquals(0, Rm.run(temp, new String[] {"-rf", "d1"}, psErr));

    assertEquals(0, Grep.run(temp, new String[] {"alpha", "sample.txt"}, in1, psOut, psErr));
    assertEquals(1, Grep.run(temp, new String[] {"NO_MATCH", "sample.txt"}, in1, psOut, psErr));
    assertEquals(
        0, Cut.run(temp, new String[] {"-d", ":", "-f", "1", "sample.txt"}, in1, psOut, psErr));
    assertEquals(0, Uniq.run(temp, new String[] {"-c", "sample.txt"}, in1, psOut, psErr));

    // 2. Direct unshielded ProcessIo via HostRuntime + mid-block cooperative cancellation of Sleep
    ProcessTable table = new ProcessTable();
    ProcessRecord dummyRecord =
        table.createInit(
            new LaunchRequest(
                "host",
                List.of("org.espressh.jbox.JBox:wc", "-l", "sample.txt"),
                temp,
                Map.of("HOME", temp.toString()),
                List.of(temp)));
    NonCloseableProbeInput posixIn = new NonCloseableProbeInput("one\ntwo\n");
    NonCloseableProbeOutput posixOut = new NonCloseableProbeOutput();
    NonCloseableProbeOutput posixErr = new NonCloseableProbeOutput();
    ProcessIo directIo = new ProcessIo(posixIn, posixOut, posixErr);
    assertNotNull(dummyRecord);
    assertNotNull(directIo);

    java.util.concurrent.CompletableFuture<Integer> sleepResult =
        new java.util.concurrent.CompletableFuture<>();
    Thread sleepWorker =
        new Thread(
            () -> {
              try (var scope = CommandScope.enter()) {
                try {
                  sleepResult.complete(scope.complete(Sleep.run(new String[] {"30"}, psErr)));
                } catch (CommandScope.Interrupted cancelled) {
                  sleepResult.complete(scope.complete(130));
                }
              }
            },
            "test-coreutils-sleep");
    sleepWorker.start();
    long sleepWaitDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (sleepWorker.getState() != Thread.State.TIMED_WAITING
        && System.nanoTime() < sleepWaitDeadline) {
      Thread.sleep(10);
    }
    assertEquals(Thread.State.TIMED_WAITING, sleepWorker.getState(), "sleep must actually block");
    sleepWorker.interrupt();
    assertEquals(
        130,
        sleepResult.get(3, java.util.concurrent.TimeUnit.SECONDS),
        "Blocked sleep must return 130");
    sleepWorker.join(2000);
    assertFalse(sleepWorker.isAlive());

    // Mid-block cooperative cancellation of Cat reading a blocking unshielded InputStream
    java.util.concurrent.CountDownLatch enteredCatRead = new java.util.concurrent.CountDownLatch(1);
    AtomicBoolean blockingCatInClosed = new AtomicBoolean();
    InputStream blockingCatIn =
        new InputStream() {
          @Override
          public int read() throws java.io.IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
          }

          @Override
          public int read(byte[] b, int off, int len) throws java.io.IOException {
            enteredCatRead.countDown();
            try {
              Thread.sleep(30_000);
              return -1;
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new java.io.InterruptedIOException();
            }
          }

          @Override
          public void close() {
            blockingCatInClosed.set(true);
            throw new AssertionError("Borrowed blocking Cat stream must not be closed");
          }
        };
    java.util.concurrent.CompletableFuture<Integer> catResult =
        new java.util.concurrent.CompletableFuture<>();
    Thread catWorker =
        new Thread(
            () -> {
              try (var scope = CommandScope.enter()) {
                try {
                  catResult.complete(
                      scope.complete(Cat.run(temp, new String[] {"-"}, blockingCatIn, psOut, psErr)));
                } catch (CommandScope.Interrupted cancelled) {
                  catResult.complete(scope.complete(130));
                }
              }
            },
            "test-cat-block");
    catWorker.start();
    assertTrue(
        enteredCatRead.await(5, java.util.concurrent.TimeUnit.SECONDS),
        "Cat must enter blocking read");
    catWorker.interrupt();
    assertEquals(130, catResult.get(3, java.util.concurrent.TimeUnit.SECONDS));
    catWorker.join(2000);
    assertFalse(catWorker.isAlive());
    assertFalse(blockingCatInClosed.get());

    // 3. Both ShellLineEditor and JlineLineEditorProvider
    for (LineEditor editor :
        List.of(
            new ShellLineEditor(
                new NonCloseableProbeInput("echo ok\n"),
                posixOut,
                () -> false),
            new JlineLineEditorProvider()
                .create(new NonCloseableProbeInput("echo ok\n"), posixOut, () -> false))) {
      try (editor) {
        assertEquals("echo ok", editor.readLine("esh> "));
      }
    }

    assertFalse(in1.closeAttempted.get());
    assertFalse(out1.closeAttempted.get());
    assertFalse(err1.closeAttempted.get());
    assertFalse(posixIn.closeAttempted.get());
    assertFalse(posixOut.closeAttempted.get());
    assertFalse(posixErr.closeAttempted.get());
  }

  @Test
  void commandScopeThreadLocalClearsOnSuccessExceptionCancelAndManagedWorker() {
    assertFalse(CommandScope.hasThreadLocalBinding());

    // Normal completion
    try (var scope = CommandScope.enter()) {
      assertTrue(CommandScope.hasThreadLocalBinding());
      assertEquals(0, scope.complete(0));
    }
    assertFalse(CommandScope.hasThreadLocalBinding());

    // Uncaught exception
    assertThrows(
        IllegalStateException.class,
        () -> {
          try (var scope = CommandScope.enter()) {
            assertTrue(CommandScope.hasThreadLocalBinding());
            throw new IllegalStateException("boom");
          }
        });
    assertFalse(CommandScope.hasThreadLocalBinding());

    // Cooperative cancellation
    try (var scope = CommandScope.enter()) {
      scope.cancel();
      assertThrows(CommandScope.Interrupted.class, CommandScope::check);
      assertEquals(130, scope.complete(0));
    }
    assertFalse(CommandScope.hasThreadLocalBinding());

    // Managed Guest worker lifecycle (cross-thread interrupt + endApplet cleanup)
    JBox.beginApplet(42L);
    assertTrue(CommandScope.hasThreadLocalBinding());
    try (var scope = CommandScope.enter()) {
      assertTrue(JBox.interruptApplet(42L));
      assertEquals(130, scope.complete(0));
    } finally {
      JBox.endApplet(42L);
    }
    assertFalse(CommandScope.hasThreadLocalBinding());
  }

  static final AtomicBoolean ROGUE_INITIALIZED_OR_CONSTRUCTED = new AtomicBoolean();

  public static final class RogueLineEditorProvider implements LineEditorProvider {
    static {
      ROGUE_INITIALIZED_OR_CONSTRUCTED.set(true);
    }

    public RogueLineEditorProvider() {
      ROGUE_INITIALIZED_OR_CONSTRUCTED.set(true);
    }

    @Override
    public String id() {
      return "jline";
    }

    @Override
    public LineEditor create(
        InputStream borrowedIn, OutputStream borrowedOut, LineEditor.OptionalLfConsumer optionalLf) {
      throw new AssertionError("Rogue provider must never be invoked");
    }
  }

  @Test
  void bootTimeLineEditorDiscoveryVerifiesIdentityAndProvenanceBeforeInstantiation(
      @TempDir Path temp) throws Exception {
    ROGUE_INITIALIZED_OR_CONSTRUCTED.set(false);
    Path bootstrap = resolveBootstrapPath();
    assertNotNull(HostLauncher.discoverLineEditorProvider("", bootstrap));
    assertEquals("jline", HostLauncher.discoverLineEditorProvider("jline", bootstrap).id());
    assertNull(HostLauncher.discoverLineEditorProvider("none", bootstrap));
    assertNull(HostLauncher.discoverLineEditorProvider("shell", bootstrap));

    try (URLClassLoader emptyLoader = new URLClassLoader(new java.net.URL[0], null)) {
      assertNull(HostLauncher.discoverLineEditorProvider("", emptyLoader, bootstrap));
    }

    String rogueClassName =
        Ring0RuntimeValidationTest.class.getName() + "$RogueLineEditorProvider";
    Path fakeTrustedBoot = Files.createDirectories(temp.resolve("fakerepo/runtime/target/classes"));
    Path fakeTrustedJline =
        Files.createDirectories(temp.resolve("fakerepo/jvk-mod-jline/target/classes"));
    Path trustedSvc =
        fakeTrustedJline.resolve("META-INF/services/" + LineEditorProvider.class.getName());
    Files.createDirectories(trustedSvc.getParent());
    Files.writeString(trustedSvc, rogueClassName + "\n", StandardCharsets.UTF_8);

    try (URLClassLoader rogueInTrustedContainer =
        new URLClassLoader(
            new java.net.URL[] {fakeTrustedJline.toUri().toURL()},
            Ring0RuntimeValidationTest.class.getClassLoader())) {
      assertNull(
          HostLauncher.discoverLineEditorProvider("", rogueInTrustedContainer, fakeTrustedBoot));
      assertFalse(
          ROGUE_INITIALIZED_OR_CONSTRUCTED.get(),
          "Unlisted provider class must not be class-initialized or constructed");
    }

    Path untrustedDir = Files.createDirectories(temp.resolve("untrusted_mod"));
    Path untrustedSvc =
        untrustedDir.resolve("META-INF/services/" + LineEditorProvider.class.getName());
    Files.createDirectories(untrustedSvc.getParent());
    Files.writeString(
        untrustedSvc,
        JlineLineEditorProvider.class.getName() + "\n" + rogueClassName + "\n",
        StandardCharsets.UTF_8);

    try (URLClassLoader untrustedLoader =
        new URLClassLoader(new java.net.URL[] {untrustedDir.toUri().toURL()}, null)) {
      assertNull(HostLauncher.discoverLineEditorProvider("", untrustedLoader, fakeTrustedBoot));
      assertFalse(ROGUE_INITIALIZED_OR_CONSTRUCTED.get());
    }
  }

  @Test
  void nestedEshBatchAndCrlfHandoffPassesWithAndWithoutJline(@TempDir Path temp) throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = resolveBootstrapPath();

    LineEditorProvider jline = new JlineLineEditorProvider();
    int jlineLfPrompts =
        verifyNestedHandoff(home, bootstrap, temp.resolve("jline_lf"), "\n", jline);
    int jlineCrlfPrompts =
        verifyNestedHandoff(home, bootstrap, temp.resolve("jline_crlf"), "\r\n", jline);
    assertEquals(
        jlineLfPrompts, jlineCrlfPrompts, "JLine CRLF must not leak extra empty prompt to child esh");

    int shellLfPrompts =
        verifyNestedHandoff(home, bootstrap, temp.resolve("shell_lf"), "\n", null);
    int shellCrlfPrompts =
        verifyNestedHandoff(home, bootstrap, temp.resolve("shell_crlf"), "\r\n", null);
    assertEquals(
        shellLfPrompts, shellCrlfPrompts, "Shell CRLF must not leak extra empty prompt to child esh");
  }

  private static int verifyNestedHandoff(
      Path home, Path bootstrap, Path work, String eol, LineEditorProvider provider)
      throws Exception {
    Path sub = Files.createDirectories(work.resolve("sub"));
    CaptureStream out = new CaptureStream();
    CaptureStream err = new CaptureStream();
    Map<String, String> env = Map.of("HOME", work.toString());
    LaunchRequest initReq =
        new LaunchRequest("host", List.of("org.espressh.jbox.JBox:init"), work, env, List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), out, err, 8192),
            16,
            true,
            provider)) {
      var initExec = kernel.startInit(initReq);
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (kernel.initialTerminal() == null && System.nanoTime() < deadline) {
        Thread.sleep(15);
      }
      var vt = kernel.initialTerminal();
      assertNotNull(vt, "Initial terminal was not created");
      waitForText(out, "esh> ");

      // Feed entire multi-line nested session in one single VTS batch write!
      String batch =
          String.join(
                  eol,
                  "esh",
                  "cd sub",
                  "pwd > child_pwd.txt",
                  "echo NESTED_OK > sequence.txt",
                  "exit",
                  "pwd > parent_pwd.txt",
                  "echo PARENT_OK >> sub/sequence.txt",
                  "exit",
                  "y")
              + eol;
      kernel.terminals().input(vt.terminal().frontendId(), batch.getBytes(StandardCharsets.UTF_8));

      waitForFile(sub.resolve("child_pwd.txt"), sub.toRealPath().toString());
      waitForFile(work.resolve("parent_pwd.txt"), work.toRealPath().toString());
      waitForFile(sub.resolve("sequence.txt"), "NESTED_OK\nPARENT_OK");

      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
      assertEquals("", err.text().trim(), "Unexpected stderr: " + err.text());
      int prompts = 0, idx = 0;
      String rendered = out.text();
      while ((idx = rendered.indexOf("esh> ", idx)) >= 0) {
        prompts++;
        idx += 5;
      }
      return prompts;
    }
  }

  @Test
  void inStreamCtrlCOrderingCancelsOnlyPreInterruptInputAcrossModes(@TempDir Path temp)
      throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = resolveBootstrapPath();

    for (LineEditorProvider provider : java.util.Arrays.asList(new JlineLineEditorProvider(), null)) {
      String tag = provider == null ? "shell" : "jline";
      verifyConsoleInterruptCase(home, bootstrap, temp.resolve(tag + "_split"), provider, "split");
      verifyConsoleInterruptCase(home, bootstrap, temp.resolve(tag + "_same"), provider, "same");
      verifyConsoleInterruptCase(home, bootstrap, temp.resolve(tag + "_wait"), provider, "wait");
    }
  }

  private static void verifyConsoleInterruptCase(
      Path home, Path bootstrap, Path work, LineEditorProvider provider, String mode)
      throws Exception {
    Files.createDirectories(work);
    CaptureStream out = new CaptureStream(), err = new CaptureStream();
    java.io.PipedOutputStream pipeWriter = new java.io.PipedOutputStream();
    java.io.PipedInputStream pipeReader = new java.io.PipedInputStream(pipeWriter, 4096);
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
                new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), out, err, 8192),
                16,
                true,
                provider);
        HostConsole console =
            new HostConsole(
                kernel.terminals(),
                () -> {
                  var t = kernel.initialTerminal();
                  return t == null ? null : t.terminal();
                },
                pipeReader,
                new PrintStream(err, true, StandardCharsets.UTF_8))) {
      console.start();
      var initExec = kernel.startInit(initReq);
      waitForText(out, "esh> ");

      if (mode.equals("split")) {
        pipeWriter.write("echo DISCARD".getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
        Thread.sleep(150);
        pipeWriter.write("\u0003echo KEEP > keep.txt\n".getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
      } else if (mode.equals("same")) {
        pipeWriter.write(
            "echo DISCARD\u0003echo KEEP > keep.txt\n".getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
      } else {
        pipeWriter.write("echo DISCARD".getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
        Thread.sleep(100);
        out.clear();
        pipeWriter.write(new byte[] {3});
        pipeWriter.flush();
        waitForText(out, "esh> ");
        pipeWriter.write("echo KEEP > keep.txt\n".getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
      }

      waitForFile(work.resolve("keep.txt"), "KEEP");
      pipeWriter.write("echo NEXT > next.txt\nexit\ny\n".getBytes(StandardCharsets.UTF_8));
      pipeWriter.flush();
      pipeWriter.close();

      waitForFile(work.resolve("next.txt"), "NEXT");
      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
      assertEquals("KEEP\n", Files.readString(work.resolve("keep.txt"), StandardCharsets.UTF_8));
      assertEquals("NEXT\n", Files.readString(work.resolve("next.txt"), StandardCharsets.UTF_8));
    }
  }

  @Test
  void crlfAndStandaloneCrHandoffToRawByteCatPreservesExactPayload(@TempDir Path temp)
      throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = resolveBootstrapPath();
    byte[] expected = "DATA\r\n".getBytes(StandardCharsets.UTF_8);
    byte[] expectedWithIntentionalBlank = "\nDATA\r\n".getBytes(StandardCharsets.UTF_8);

    for (LineEditorProvider provider : java.util.Arrays.asList(new JlineLineEditorProvider(), null)) {
      String tag = provider == null ? "shell" : "jline";
      assertArrayEquals(
          expected,
          runRawCatSession(
              home,
              bootstrap,
              temp.resolve(tag + "_batch_crlf"),
              provider,
              List.of("cat > raw.bin\r\nDATA\r\n"),
              0));
      assertArrayEquals(
          expected,
          runRawCatSession(
              home,
              bootstrap,
              temp.resolve(tag + "_split_crlf"),
              provider,
              List.of("cat > raw.bin\r", "\nDATA\r\n"),
              150));
      assertArrayEquals(
          expected,
          runRawCatSession(
              home,
              bootstrap,
              temp.resolve(tag + "_batch_cr"),
              provider,
              List.of("cat > raw.bin\rDATA\r\n"),
              0));
      assertArrayEquals(
          expected,
          runRawCatSession(
              home,
              bootstrap,
              temp.resolve(tag + "_split_cr"),
              provider,
              List.of("cat > raw.bin\r", "DATA\r\n"),
              150));
      assertArrayEquals(
          expectedWithIntentionalBlank,
          runRawCatSession(
              home,
              bootstrap,
              temp.resolve(tag + "_blank_line"),
              provider,
              List.of("cat > raw.bin\r\n\nDATA\r\n"),
              0));
    }
  }

  private static byte[] runRawCatSession(
      Path home,
      Path bootstrap,
      Path work,
      LineEditorProvider provider,
      List<String> chunks,
      long delayMs)
      throws Exception {
    Files.createDirectories(work);
    CaptureStream out = new CaptureStream(), err = new CaptureStream();
    java.io.PipedOutputStream pipeWriter = new java.io.PipedOutputStream();
    java.io.PipedInputStream pipeReader = new java.io.PipedInputStream(pipeWriter, 4096);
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
                new JVK.Frontend(true, new VirtualTerminalService.Size(80, 24), out, err, 8192),
                16,
                true,
                provider);
        HostConsole console =
            new HostConsole(
                kernel.terminals(),
                () -> {
                  var t = kernel.initialTerminal();
                  return t == null ? null : t.terminal();
                },
                pipeReader,
                new PrintStream(err, true, StandardCharsets.UTF_8))) {
      console.start();
      var initExec = kernel.startInit(initReq);
      waitForText(out, "esh> ");

      for (int i = 0; i < chunks.size(); i++) {
        if (i > 0 && delayMs > 0) Thread.sleep(delayMs);
        pipeWriter.write(chunks.get(i).getBytes(StandardCharsets.UTF_8));
        pipeWriter.flush();
      }
      pipeWriter.close();

      initExec.cleanupCompletion().get();
      var shutdown = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
      return Files.readAllBytes(work.resolve("raw.bin"));
    }
  }

  @Test
  void concurrentDualVtIsolationInterruptsLifecycleAndDeterministicFrontendLoss(@TempDir Path temp)
      throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = resolveBootstrapPath();
    Path dir1 = Files.createDirectories(temp.resolve("vt1"));
    Path dir2 = Files.createDirectories(temp.resolve("vt2"));

    for (boolean loseInitial : List.of(true, false)) {
      CaptureStream out1 = new CaptureStream(), err1 = new CaptureStream();
      CaptureStream out2 = new CaptureStream(), err2 = new CaptureStream();
      Map<String, String> env = Map.of("HOME", temp.toString());
      LaunchRequest initReq =
          new LaunchRequest("host", List.of("org.espressh.jbox.JBox:init"), temp, env, List.of(bootstrap));
      LaunchRequest eshReq =
          new LaunchRequest("host", List.of("org.espressh.jbox.JBox:esh"), temp, env, List.of(bootstrap));

      try (JVK kernel =
          new JVK(
              home,
              bootstrap,
              new JVK.Frontend(false, new VirtualTerminalService.Size(80, 24), out1, err1, 8192),
              16,
              true,
              new JlineLineEditorProvider())) {
        var initExec = kernel.startInit(initReq);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (kernel.initialTerminal() == null && System.nanoTime() < deadline) {
          Thread.sleep(15);
        }
        var vt1 = kernel.initialTerminal();
        assertNotNull(vt1);
        var vt2 =
            kernel.startTerminal(
                1, eshReq, false, new VirtualTerminalService.Size(80, 24), out2, err2, 8192);
        waitForText(out1, "esh> ");
        waitForText(out2, "esh> ");

        // 1. Concurrent cwd, env, and file output isolation
        out1.clear();
        out2.clear();
        kernel
            .terminals()
            .input(
                vt1.terminal().frontendId(),
                ("cd " + dir1 + "\nexport TAG=ONE\nexport -p\npwd > p1.txt\n")
                    .getBytes(StandardCharsets.UTF_8));
        kernel
            .terminals()
            .input(
                vt2.terminal().frontendId(),
                ("cd " + dir2 + "\nexport TAG=TWO\nexport -p\npwd > p2.txt\n")
                    .getBytes(StandardCharsets.UTF_8));
        waitForFile(dir1.resolve("p1.txt"), dir1.toRealPath().toString());
        waitForFile(dir2.resolve("p2.txt"), dir2.toRealPath().toString());
        waitForText(out1, "export TAG='ONE'");
        waitForText(out2, "export TAG='TWO'");
        assertFalse(out1.text().contains("export TAG='TWO'"));
        assertFalse(out2.text().contains("export TAG='ONE'"));

        // 2. Prompt Ctrl-C clears partial command without executing it
        kernel
            .terminals()
            .input(
                vt1.terminal().frontendId(),
                "echo BAD > should_not_exist.txt".getBytes(StandardCharsets.UTF_8));
        Thread.sleep(80);
        out1.clear();
        kernel.terminals().interrupt(vt1.terminal().frontendId());
        waitForText(out1, "esh> ");
        kernel
            .terminals()
            .input(
                vt1.terminal().frontendId(),
                "echo AFTER_PROMPT_INT > prompt_ok.txt\n".getBytes(StandardCharsets.UTF_8));
        waitForFile(dir1.resolve("prompt_ok.txt"), "AFTER_PROMPT_INT");
        assertFalse(Files.exists(dir1.resolve("should_not_exist.txt")));

        // 3. Explicit runat lifecycle targets rejected in foreground and background
        err1.clear();
        kernel
            .terminals()
            .input(
                vt1.terminal().frontendId(),
                "runat host jbox:shutdown &\nrunat host jbox:esh\n".getBytes(StandardCharsets.UTF_8));
        waitForText(err1, "CONFIG_ERROR");

        // 4. Foreground command Ctrl-C isolates VT1 from VT2
        Path vt2CatOut = dir2.resolve("vt2_cat_" + loseInitial + ".txt");
        kernel
            .terminals()
            .input(
                vt2.terminal().frontendId(),
                ("cat > " + vt2CatOut + "\nBEFORE_INT\n").getBytes(StandardCharsets.UTF_8));
        kernel.terminals().input(vt1.terminal().frontendId(), "cat\n".getBytes(StandardCharsets.UTF_8));
        Thread.sleep(150);
        out1.clear();
        kernel.terminals().interrupt(vt1.terminal().frontendId());
        waitForText(out1, "esh> ");
        kernel
            .terminals()
            .input(
                vt1.terminal().frontendId(),
                "echo VT1_RECOVERED > recovered.txt\n".getBytes(StandardCharsets.UTF_8));
        waitForFile(dir1.resolve("recovered.txt"), "VT1_RECOVERED");

        // VT2's cat must still be running and writing new lines!
        kernel
            .terminals()
            .input(vt2.terminal().frontendId(), "AFTER_INT\n".getBytes(StandardCharsets.UTF_8));
        waitForFile(vt2CatOut, "BEFORE_INT\nAFTER_INT");
        out2.clear();
        kernel.terminals().interrupt(vt2.terminal().frontendId());
        waitForText(out2, "esh> ");
        kernel
            .terminals()
            .input(
                vt2.terminal().frontendId(),
                "echo VT2_PROMPT_BACK > vt2_back.txt\n".getBytes(StandardCharsets.UTF_8));
        waitForFile(dir2.resolve("vt2_back.txt"), "VT2_PROMPT_BACK");

        // 5. Deterministic frontendLost classification (CANCELLED) while surviving VT stays usable
        var victim = loseInitial ? vt1 : vt2;
        var survivor = loseInitial ? vt2 : vt1;
        Path survivorDir = loseInitial ? dir2 : dir1;
        kernel
            .terminals()
            .input(victim.terminal().frontendId(), "cat\n".getBytes(StandardCharsets.UTF_8));
        Thread.sleep(150);
        long victimCatPid = kernel.terminals().foreground(victim.terminal().id());
        assertNotEquals(victim.execution().process().pid(), victimCatPid);

        kernel.frontendLost(victim.terminal().frontendId());
        victim.execution().cleanupCompletion().get();
        assertEquals(
            ProcessState.CANCELLED,
            victim.execution().process().state(),
            "Lost terminal esh should deterministically transition to CANCELLED");

        Path survivedMarker = survivorDir.resolve("survived_" + loseInitial + ".txt");
        kernel
            .terminals()
            .input(
                survivor.terminal().frontendId(),
                ("echo SURVIVED_OK > " + survivedMarker + "\n").getBytes(StandardCharsets.UTF_8));
        waitForFile(survivedMarker, "SURVIVED_OK");

        var shutdown = kernel.requestShutdown(Duration.ofSeconds(10)).get();
        assertTrue(shutdown.complete() && shutdown.unconfirmed().isEmpty());
        initExec.cleanupCompletion().get();
      }
    }

    // Verify no lingering jvp-* worker threads after JVK close
    Set<String> leftoverJvpThreads =
        Thread.getAllStackTraces().keySet().stream()
            .filter(Thread::isAlive)
            .map(Thread::getName)
            .filter(name -> name.startsWith("jvp-"))
            .collect(Collectors.toSet());
    assertEquals(Set.of(), leftoverJvpThreads, "All jvp-* threads must terminate after shutdown");
  }

  @Test
  void lastFrontendUnexpectedLossTriggersOrderlyShutdown(@TempDir Path temp) throws Exception {
    Path home = Path.of(System.getProperty("java.home")).toRealPath();
    Path bootstrap = resolveBootstrapPath();
    CaptureStream out = new CaptureStream(), err = new CaptureStream();
    LaunchRequest initReq =
        new LaunchRequest(
            "host",
            List.of("org.espressh.jbox.JBox:init"),
            temp,
            Map.of("HOME", temp.toString()),
            List.of(bootstrap));

    try (JVK kernel =
        new JVK(
            home,
            bootstrap,
            new JVK.Frontend(false, new VirtualTerminalService.Size(80, 24), out, err, 8192),
            16,
            true,
            new JlineLineEditorProvider())) {
      var initExec = kernel.startInit(initReq);
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (kernel.initialTerminal() == null && System.nanoTime() < deadline) {
        Thread.sleep(15);
      }
      var vt = kernel.initialTerminal();
      assertNotNull(vt);
      waitForText(out, "esh> ");

      // Disconnect the ONLY attached frontend -> JVK must automatically coordinate shutdown!
      kernel.frontendLost(vt.terminal().frontendId());
      vt.execution().cleanupCompletion().get();
      initExec.cleanupCompletion().get();
      assertTrue(initExec.process().state().terminal());
    }
  }
}

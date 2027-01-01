package org.espressh.jbox.tck;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.coreutils.CoreutilsRegistry;
import org.espressh.jbox.spi.FsContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Shared Ring 0 Program Contract TCK (§4.2).
 *
 * <p>Executed in both {@code espressh-jbox} (pure-JDK standalone contract) and {@code
 * espressh-runtime} (HostRuntime / JBoxHost integration contract) to guarantee identical behavior
 * for borrowed-stream ownership, concurrent isolation, cooperative cancellation ({@code 130}), and
 * zero thread/resource leakage.
 */
public abstract class AppletContractTest {

  protected abstract int invokeApplet(String name, String[] args, FsContext ctx) throws Exception;

  protected static final class TrackingInputStream extends InputStream {
    private final InputStream delegate;
    final AtomicInteger closeCalls = new AtomicInteger();

    public TrackingInputStream(InputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read() throws IOException {
      return delegate.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      return delegate.read(b, off, len);
    }

    @Override
    public void close() {
      closeCalls.incrementAndGet();
    }
  }

  protected static final class TrackingOutputStream extends OutputStream {
    private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();
    final AtomicInteger closeCalls = new AtomicInteger();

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
      closeCalls.incrementAndGet();
    }

    public String utf8() {
      return delegate.toString(StandardCharsets.UTF_8);
    }
  }

  protected static final class TestFsContext implements FsContext {
    private final Path cwd;
    private final Map<String, String> env;
    private final TrackingInputStream in;
    private final TrackingOutputStream out;
    private final TrackingOutputStream err;
    private final AtomicBoolean interrupted;

    public TestFsContext(
        Path cwd,
        Map<String, String> env,
        InputStream rawIn,
        AtomicBoolean interrupted) {
      this.cwd = cwd;
      this.env = Map.copyOf(env);
      this.in = new TrackingInputStream(rawIn);
      this.out = new TrackingOutputStream();
      this.err = new TrackingOutputStream();
      this.interrupted = interrupted;
    }

    @Override
    public InputStream in() {
      return in;
    }

    @Override
    public OutputStream out() {
      return out;
    }

    @Override
    public OutputStream err() {
      return err;
    }

    @Override
    public boolean isInterrupted() {
      return interrupted.get();
    }

    @Override
    public Path cwd() {
      return cwd;
    }

    @Override
    public Map<String, String> env() {
      return env;
    }

    public void assertBorrowedStreamsOpen(String label) {
      assertEquals(0, in.closeCalls.get(), label + ": must never close borrowed stdin");
      assertEquals(0, out.closeCalls.get(), label + ": must never close borrowed stdout");
      assertEquals(0, err.closeCalls.get(), label + ": must never close borrowed stderr");
    }

    public String outText() {
      return out.utf8();
    }

    public String errText() {
      return err.utf8();
    }
  }

  @Test
  void allRegistryCoreutilsImplementPureJdkAppletContract() {
    Set<String> expected =
        Set.of(
            "cat", "ls", "wc", "head", "tail", "sort", "date", "sleep",
            "mkdir", "touch", "rm", "cp", "mv", "stat",
            "grep", "cut", "uniq");
    assertEquals(expected, CoreutilsRegistry.names());
    for (String name : expected) {
      assertNotNull(CoreutilsRegistry.find(name), "Missing Applet for " + name);
    }
  }

  @Test
  void borrowedStreamsAreNeverClosedAcrossSuccessErrorAndCancel(@TempDir Path temp)
      throws Exception {
    Path sample = temp.resolve("sample.txt");
    Files.writeString(sample, "b:2\na:1\na:1\nc:3\n", StandardCharsets.UTF_8);

    List<Object[]> successCases =
        List.of(
            new Object[] {"cat", new String[] {"sample.txt"}, ""},
            new Object[] {"ls", new String[] {"."}, ""},
            new Object[] {"wc", new String[] {"-lwmc", "sample.txt"}, ""},
            new Object[] {"head", new String[] {"-n", "2", "sample.txt"}, ""},
            new Object[] {"tail", new String[] {"-n", "2", "sample.txt"}, ""},
            new Object[] {"sort", new String[] {"sample.txt"}, ""},
            new Object[] {"date", new String[] {"-u", "+%Y"}, ""},
            new Object[] {"sleep", new String[] {"0.001s"}, ""},
            new Object[] {"mkdir", new String[] {"d1"}, ""},
            new Object[] {"touch", new String[] {"t1.txt"}, ""},
            new Object[] {"cp", new String[] {"t1.txt", "t2.txt"}, ""},
            new Object[] {"mv", new String[] {"t2.txt", "t3.txt"}, ""},
            new Object[] {"stat", new String[] {"t3.txt"}, ""},
            new Object[] {"rm", new String[] {"t3.txt"}, ""},
            new Object[] {"grep", new String[] {"a:1", "sample.txt"}, ""},
            new Object[] {"cut", new String[] {"-d", ":", "-f", "1", "sample.txt"}, ""},
            new Object[] {"uniq", new String[] {"sample.txt"}, ""});

    for (Object[] spec : successCases) {
      String name = (String) spec[0];
      String[] args = (String[]) spec[1];
      String stdin = (String) spec[2];

      // 1. Success path
      TestFsContext okCtx =
          new TestFsContext(
              temp,
              Map.of(),
              new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
              new AtomicBoolean(false));
      int rc = invokeApplet(name, args, okCtx);
      assertEquals(0, rc, name + " success path failed; err=" + okCtx.errText());
      okCtx.assertBorrowedStreamsOpen(name + " (success)");
      assertFalse(
          CommandScope.hasThreadLocalBinding(),
          name + " leaked CommandScope ThreadLocal after success");

      // 2. Error path (unsupported flag)
      TestFsContext errCtx =
          new TestFsContext(
              temp,
              Map.of(),
              new ByteArrayInputStream(new byte[0]),
              new AtomicBoolean(false));
      int errRc = invokeApplet(name, new String[] {"-Z"}, errCtx);
      assertNotEquals(0, errRc, name + " error path should return non-zero");
      errCtx.assertBorrowedStreamsOpen(name + " (error)");
      assertFalse(
          CommandScope.hasThreadLocalBinding(),
          name + " leaked CommandScope ThreadLocal after error");

      // 3. Pre-cancelled path -> must return 130 and never close borrowed streams
      TestFsContext cancelCtx =
          new TestFsContext(
              temp,
              Map.of(),
              new ByteArrayInputStream("line\n".getBytes(StandardCharsets.UTF_8)),
              new AtomicBoolean(true));
      int cancelRc = invokeApplet(name, args, cancelCtx);
      assertEquals(130, cancelRc, name + " pre-cancelled path must return 130");
      cancelCtx.assertBorrowedStreamsOpen(name + " (cancelled)");
      assertFalse(
          CommandScope.hasThreadLocalBinding(),
          name + " leaked CommandScope ThreadLocal after cancel");
    }
  }

  @Test
  void concurrentInvocationsWithDistinctCwdAndSameRelativeFilenamesDoNotInterfere(
      @TempDir Path temp) throws Exception {
    int workers = 8;
    int rounds = 5;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(workers);
    try {
      for (int id = 0; id < workers; id++) {
        final int workerId = id;
        Path dir = Files.createDirectories(temp.resolve("worker-" + workerId));
        String marker = "MARKER_W" + workerId;
        Files.writeString(
            dir.resolve("shared.txt"),
            marker + "_C\n" + marker + "_A\n" + marker + "_B\n",
            StandardCharsets.UTF_8);

        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  assertTrue(start.await(10, TimeUnit.SECONDS));
                  for (int r = 0; r < rounds; r++) {
                    Map<String, String> env = Map.of("WORKER_ID", Integer.toString(workerId));

                    TestFsContext catCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(0, invokeApplet("cat", new String[] {"shared.txt"}, catCtx));
                    assertTrue(catCtx.outText().contains(marker + "_A"));
                    assertFalse(catCtx.outText().contains("MARKER_W" + ((workerId + 1) % workers)));
                    catCtx.assertBorrowedStreamsOpen("concurrent cat");

                    TestFsContext sortCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(
                        0, invokeApplet("sort", new String[] {"-o", "sorted.txt", "shared.txt"}, sortCtx));
                    assertEquals(
                        marker + "_A\n" + marker + "_B\n" + marker + "_C\n",
                        Files.readString(dir.resolve("sorted.txt"), StandardCharsets.UTF_8));
                    sortCtx.assertBorrowedStreamsOpen("concurrent sort");

                    TestFsContext grepCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(0, invokeApplet("grep", new String[] {marker + "_B", "sorted.txt"}, grepCtx));
                    assertEquals(marker + "_B\n", grepCtx.outText());

                    TestFsContext cpCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(0, invokeApplet("cp", new String[] {"sorted.txt", "tmp.txt"}, cpCtx));
                    TestFsContext mvCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(0, invokeApplet("mv", new String[] {"tmp.txt", "moved.txt"}, mvCtx));
                    TestFsContext rmCtx = new TestFsContext(dir, env, InputStream.nullInputStream(), new AtomicBoolean(false));
                    assertEquals(0, invokeApplet("rm", new String[] {"moved.txt"}, rmCtx));
                    assertFalse(Files.exists(dir.resolve("moved.txt")));
                  }
                  return null;
                }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void cancellationInterruptsBlockingReadAndSleepReturns130AndPreservesBorrowedStreams(
      @TempDir Path temp) throws Exception {
    // 1. Mid-flight cancellation of blocking sleep
    AtomicBoolean sleepCancel = new AtomicBoolean(false);
    TestFsContext sleepCtx =
        new TestFsContext(temp, Map.of(), InputStream.nullInputStream(), sleepCancel);
    AtomicInteger sleepRc = new AtomicInteger(-1);
    Thread sleepThread =
        new Thread(
            () -> {
              try {
                sleepRc.set(invokeApplet("sleep", new String[] {"30"}, sleepCtx));
              } catch (Throwable t) {
                throw new RuntimeException(t);
              }
            });
    sleepThread.start();
    Thread.sleep(60);
    sleepCancel.set(true);
    sleepThread.interrupt();
    sleepThread.join(5000);
    assertFalse(sleepThread.isAlive(), "sleep must exit promptly on cancellation");
    assertEquals(130, sleepRc.get());
    sleepCtx.assertBorrowedStreamsOpen("cancelled sleep");

    // 2. Mid-flight cancellation of blocking stdin read on cat
    CountDownLatch readEntered = new CountDownLatch(1);
    InputStream blockingStdin =
        new InputStream() {
          @Override
          public int read() throws IOException {
            readEntered.countDown();
            try {
              Thread.sleep(30_000);
              return -1;
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IOException("interrupted", e);
            }
          }
        };
    AtomicBoolean catCancel = new AtomicBoolean(false);
    TestFsContext catCtx = new TestFsContext(temp, Map.of(), blockingStdin, catCancel);
    AtomicInteger catRc = new AtomicInteger(-1);
    Thread catThread =
        new Thread(
            () -> {
              try {
                catRc.set(invokeApplet("cat", new String[0], catCtx));
              } catch (Throwable t) {
                throw new RuntimeException(t);
              }
            });
    catThread.start();
    assertTrue(readEntered.await(5, TimeUnit.SECONDS), "cat must enter blocking stdin read");
    catCancel.set(true);
    catThread.interrupt();
    catThread.join(5000);
    assertFalse(catThread.isAlive(), "cat must exit promptly when blocking stdin is cancelled");
    assertEquals(130, catRc.get());
    catCtx.assertBorrowedStreamsOpen("cancelled cat");

    // 3. Subsequent normal command succeeds cleanly after cancellation
    TestFsContext afterCtx =
        new TestFsContext(
            temp,
            Map.of(),
            new ByteArrayInputStream("STILL_OK\n".getBytes(StandardCharsets.UTF_8)),
            new AtomicBoolean(false));
    assertEquals(0, invokeApplet("cat", new String[0], afterCtx));
    assertEquals("STILL_OK\n", afterCtx.outText());
    afterCtx.assertBorrowedStreamsOpen("post-cancel cat");
  }

  @Test
  void sortCleansUpSpillOnCompletion(@TempDir Path temp) throws Exception {
    checkSortSpill(temp, false);
  }

  @Test
  void sortCleansUpSpillOnCancellation(@TempDir Path temp) throws Exception {
    checkSortSpill(temp, true);
  }

  private void checkSortSpill(Path temp, boolean cancel) throws Exception {
    // Exceed the 200,000-record run limit. The last record must sort ahead of the first run.
    String rows = "z\n".repeat(200_001);
    Files.writeString(temp.resolve("unsorted.txt"), rows + "a\n");
    Set<String> before = listSortTempEntries(Set.of());
    AtomicBoolean interrupted = new AtomicBoolean();
    AtomicBoolean observedRun = new AtomicBoolean();
    // sort reads operands in order. At the final "-" the first run is closed but still needed.
    InputStream checkpoint = new InputStream() {
      @Override
      public int read() throws IOException {
        Set<String> created = listSortTempEntries(before);
        assertTrue(created.stream().anyMatch(name -> name.startsWith("jbox-sort-run-")),
            "No new sort run on disk at the stdin checkpoint");
        observedRun.set(true);
        interrupted.set(cancel);
        return -1;
      }
    };
    TestFsContext ctx = new TestFsContext(temp, Map.of(), checkpoint, interrupted);
    int threadsBefore = Thread.activeCount();
    int rc = invokeApplet("sort", new String[] {"-o", "sorted.txt", "unsorted.txt", "-"}, ctx);
    assertTrue(observedRun.get(), "sort never reached the spill checkpoint");
    assertEquals(cancel ? 130 : 0, rc, ctx::errText);
    ctx.assertBorrowedStreamsOpen("external sort");
    Set<String> leaked = listSortTempEntries(before);
    assertTrue(leaked.isEmpty(), () -> "Sort leaked temporary files: " + leaked);
    Path output = temp.resolve("sorted.txt");
    if (cancel) {
      assertTrue(Files.notExists(output), "Cancelled before merge, output must not be created");
    } else {
      assertEquals("a\n" + rows, Files.readString(output));
    }
    assertFalse(CommandScope.hasThreadLocalBinding());
    // Allow minor JVM/JUnit fluctuation, but zero new non-daemon worker threads spawned by coreutils.
    assertTrue(
        Thread.activeCount() <= threadsBefore + 2,
        "Coreutils must not leak background threads (before="
            + threadsBefore
            + ", after="
            + Thread.activeCount()
            + ")");
  }

  private static Set<String> listSortTempEntries(Set<String> exclude) throws IOException {
    try (var stream = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
      return stream
          .map(p -> p.getFileName().toString())
          .filter(name -> name.startsWith("jbox-sort-run-") || name.startsWith("jbox-sort-merge-"))
          .filter(name -> !exclude.contains(name))
          .collect(java.util.stream.Collectors.toSet());
    }
  }
}

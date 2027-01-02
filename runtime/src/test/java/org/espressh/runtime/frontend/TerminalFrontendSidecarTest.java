package org.espressh.runtime.frontend;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.espressh.core.VirtualTerminalService;
import org.espressh.runtime.JVK;
import org.espressh.runtime.TestJvkHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * F4 verification suite for {@link AwtermFrontendProvider} and {@link XtermFrontendProvider}:
 * authentication rejection, multiplexing, slow-window isolation, last-window Continue/Shutdown,
 * sidecar EOF/crash recovery, strict Host/Origin enforcement, and optional distribution fallback.
 */
final class TerminalFrontendSidecarTest {
  private static final SecureRandom RANDOM = new SecureRandom();

  // ---- Fake FrontendHost for deterministic auth / concurrency unit tests ----

  private static class RecordingFrontendHost implements FrontendHost {
    final AtomicInteger openCount = new AtomicInteger();
    final AtomicInteger lostCount = new AtomicInteger();
    final CopyOnWriteArrayList<Long> openFrontendIds = new CopyOnWriteArrayList<>();
    final CopyOnWriteArrayList<Long> lostFrontendIds = new CopyOnWriteArrayList<>();
    final AtomicLong seq = new AtomicLong(100L);

    @Override
    public AttachedTerminal openTerminal(int columns, int rows) {
      openCount.incrementAndGet();
      long id = seq.getAndIncrement();
      openFrontendIds.add(id);
      return new AttachedTerminal(id, id, id, new StubFrontendIo());
    }

    @Override
    public VirtualTerminalService.CloseIntent requestClose(long frontendId) {
      return new VirtualTerminalService.CloseIntent(
          0L, frontendId, VirtualTerminalService.CloseResult.STOP_FOREGROUND, List.of());
    }

    @Override
    public void completeNormalClose(VirtualTerminalService.CloseIntent intent) {}

    @Override
    public void decideClose(VirtualTerminalService.CloseIntent intent, boolean shutdown) {}

    @Override
    public void frontendLost(long frontendId) {
      lostCount.incrementAndGet();
      lostFrontendIds.add(frontendId);
    }
  }

  private static final class StubFrontendIo implements org.espressh.vts.FrontendIo {
    @Override
    public OutputStream input() {
      return OutputStream.nullOutputStream();
    }

    @Override
    public InputStream output() {
      return InputStream.nullInputStream();
    }

    @Override
    public void interrupt() {}

    @Override
    public void resize(int columns, int rows) {}
  }

  // ---- Real HostRuntime JVK harness ----

  private static JVK startHostJvk(Path workDir, ByteArrayOutputStream consoleOut) throws Exception {
    return TestJvkHelper.startHostJvk(workDir, consoleOut);
  }

  private static FrontendHost realHostBridge(JVK kernel, Path workDir) throws Exception {
    return TestJvkHelper.frontendHost(kernel, workDir);
  }

  private static byte[] encodeHello(int version, byte[] token) {
    byte[] out = new byte[4 + AwtermFrameCodec.TOKEN_BYTES];
    out[0] = (byte) (version >>> 24);
    out[1] = (byte) (version >>> 16);
    out[2] = (byte) (version >>> 8);
    out[3] = (byte) version;
    System.arraycopy(token, 0, out, 4, AwtermFrameCodec.TOKEN_BYTES);
    return out;
  }

  private static byte[] encodeDecideClose(long token, boolean shutdown) {
    byte[] out = new byte[9];
    for (int i = 0; i < 8; i++) {
      out[i] = (byte) (token >>> (56 - i * 8));
    }
    out[8] = (byte) (shutdown ? 1 : 0);
    return out;
  }

  // ---- F2/F4 AWTerm Sidecar Tests ----

  @Test
  void awtermAuthFailuresAllocateZeroVts(@TempDir Path tmp) {
    RecordingFrontendHost host = new RecordingFrontendHost();
    PrintStream diag = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    try (AwtermFrontendProvider provider =
        new AwtermFrontendProvider(host, Path.of(System.getProperty("java.home")), tmp, diag)) {
      // 1. Wrong token
      assertThrows(
          IOException.class,
          () ->
              provider.openWindowWithLauncher(
                  "bad-token",
                  80,
                  24,
                  (port, token) -> {
                    Thread t =
                        new Thread(
                            () -> {
                              try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                                byte[] wrong = new byte[AwtermFrameCodec.TOKEN_BYTES];
                                Arrays.fill(wrong, (byte) 0x5A);
                                AwtermFrameCodec.writeFrame(
                                    out,
                                    AwtermFrameCodec.HELLO,
                                    0L,
                                    encodeHello(
                                        AwtermFrameCodec.PROTOCOL_VERSION, wrong));
                              } catch (IOException ignored) {
                              }
                            });
                    t.setDaemon(true);
                    t.start();
                    return null;
                  }));
      assertEquals(0, host.openCount.get(), "Wrong token must allocate 0 VTs");

      // 2. Wrong protocol version
      assertThrows(
          IOException.class,
          () ->
              provider.openWindowWithLauncher(
                  "bad-version",
                  80,
                  24,
                  (port, token) -> {
                    Thread t =
                        new Thread(
                            () -> {
                              try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                                AwtermFrameCodec.writeFrame(
                                    out,
                                    AwtermFrameCodec.HELLO,
                                    0L,
                                    encodeHello(999, token));
                              } catch (IOException ignored) {
                              }
                            });
                    t.setDaemon(true);
                    t.start();
                    return null;
                  }));
      assertEquals(0, host.openCount.get(), "Wrong version must allocate 0 VTs");
    }
  }

  @Test
  void awtermMultiplexingLifecycleAndCrashRecovery(@TempDir Path tmp) throws Exception {
    ByteArrayOutputStream consoleBuf = new ByteArrayOutputStream();
    try (JVK kernel = startHostJvk(tmp, consoleBuf)) {
      FrontendHost host = realHostBridge(kernel, tmp);
      PrintStream diag = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

      AtomicInteger sidecarSpawnCount = new AtomicInteger();
      AtomicReference<Socket> sidecarSocketRef = new AtomicReference<>();
      AtomicReference<DataInputStream> sidecarInRef = new AtomicReference<>();
      AtomicReference<DataOutputStream> sidecarOutRef = new AtomicReference<>();
      AtomicInteger boundPortRef = new AtomicInteger();
      CountDownLatch connected = new CountDownLatch(1);

      AwtermFrontendProvider.SidecarLauncher fakeSidecar =
          (port, token) -> {
            sidecarSpawnCount.incrementAndGet();
            boundPortRef.set(port);
            Thread t =
                new Thread(
                    () -> {
                      try {
                        Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
                        s.setTcpNoDelay(true);
                        DataInputStream in =
                            new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        DataOutputStream out =
                            new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        AwtermFrameCodec.writeFrame(
                            out,
                            AwtermFrameCodec.HELLO,
                            0L,
                            encodeHello(AwtermFrameCodec.PROTOCOL_VERSION, token));
                        AwtermFrameCodec.Frame ok = AwtermFrameCodec.readFrame(in);
                        assertEquals(AwtermFrameCodec.HELLO_OK, ok.type());
                        sidecarSocketRef.set(s);
                        sidecarInRef.set(in);
                        sidecarOutRef.set(out);
                        connected.countDown();
                      } catch (IOException ignored) {
                      }
                    });
            t.setDaemon(true);
            t.start();
            return null;
          };

      try (AwtermFrontendProvider provider =
          new AwtermFrontendProvider(
              host, Path.of(System.getProperty("java.home")), tmp, diag)) {
        // Open 3 windows -> must reuse the single sidecar connection (spawn count == 1).
        long sid1 = provider.openWindowWithLauncher("W1", 80, 24, fakeSidecar);
        assertTrue(connected.await(5, TimeUnit.SECONDS));
        // Listener must be closed immediately after single HELLO (replay / 2nd connect rejected).
        assertThrows(
            IOException.class,
            () -> {
              try (Socket replay =
                  new Socket(InetAddress.getLoopbackAddress(), boundPortRef.get())) {
                replay.getOutputStream().write(0);
              }
            },
            "Listener must close immediately after single HELLO");

        long sid2 = provider.openWindowWithLauncher("W2", 80, 24, fakeSidecar);
        long sid3 = provider.openWindowWithLauncher("W3", 80, 24, fakeSidecar);
        assertEquals(1, sidecarSpawnCount.get(), "3 windows must share 1 sidecar");
        assertEquals(3, provider.activeSessionCount());
        // Host Console (1) + 3 sidecar windows = 4 attached terminals.
        assertEquals(4, kernel.terminals().attachedCount());

        DataInputStream sin = sidecarInRef.get();
        DataOutputStream sout = sidecarOutRef.get();

        // Collect output per session in background reader
        Map<Long, ByteArrayOutputStream> outputs = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicLong lastCloseToken = new AtomicLong(-999L);
        CountDownLatch closeTokenLatch = new CountDownLatch(1);
        Thread reader =
            new Thread(
                () -> {
                  try {
                    while (true) {
                      AwtermFrameCodec.Frame f = AwtermFrameCodec.readFrame(sin);
                      if (f.type() == AwtermFrameCodec.PTY_OUT) {
                        outputs
                            .computeIfAbsent(f.sessionId(), k -> new ByteArrayOutputStream())
                            .write(f.payload());
                      } else if (f.type() == AwtermFrameCodec.CLOSE_TOKEN) {
                        lastCloseToken.set(AwtermFrameCodec.getLong(f.payload(), 0));
                        closeTokenLatch.countDown();
                      }
                    }
                  } catch (IOException ignored) {
                  }
                });
        reader.setDaemon(true);
        reader.start();

        // Send commands to sid2 and sid3 concurrently (sid1 left idle/unread).
        AwtermFrameCodec.writeFrame(
            sout, AwtermFrameCodec.PTY_IN, sid2, "echo WIN_TWO_OK\n".getBytes(StandardCharsets.UTF_8));
        AwtermFrameCodec.writeFrame(
            sout,
            AwtermFrameCodec.PTY_IN,
            sid3,
            "echo WIN_THREE_OK\n".getBytes(StandardCharsets.UTF_8));

        waitUntil(
            () ->
                readBuf(outputs, sid2).contains("WIN_TWO_OK")
                    && readBuf(outputs, sid3).contains("WIN_THREE_OK"),
            5_000,
            "Expected output on multiplexed windows sid2 and sid3");

        // Normal close of non-last window sid1 -> CLOSE_TOKEN == 0, siblings unaffected.
        AwtermFrameCodec.writeFrame(sout, AwtermFrameCodec.REQUEST_CLOSE, sid1, null);
        assertTrue(closeTokenLatch.await(5, TimeUnit.SECONDS));
        assertEquals(0L, lastCloseToken.get(), "Non-last window close must return token 0");
        assertEquals(2, provider.activeSessionCount());
        assertEquals(3, kernel.terminals().attachedCount());

        // Simulate abrupt sidecar crash (socket EOF) while Host Console is still attached.
        sidecarSocketRef.get().close();
        waitUntil(
            () -> provider.activeSessionCount() == 0 && kernel.terminals().attachedCount() == 1,
            5_000,
            "Sidecar crash must clean up all sidecar VTs while preserving Host Console");
      }
      var stopped = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(stopped.complete(), "Shutdown must confirm all processes: " + stopped.unconfirmed());
    }
  }

  @Test
  void awtermBlockedInputDoesNotStallOtherWindows(@TempDir Path tmp) throws Exception {
    AtomicLong interruptedPid = new AtomicLong();
    VirtualTerminalService vts = new VirtualTerminalService(interruptedPid::set, () -> {});
    List<FrontendHost.AttachedTerminal> terminals = new ArrayList<>();
    List<InputStream> stdin = new ArrayList<>();
    RecordingFrontendHost host =
        new RecordingFrontendHost() {
          @Override
          public AttachedTerminal openTerminal(int columns, int rows) {
            long pid = seq.getAndIncrement();
            var vt = vts.attach(pid, new VirtualTerminalService.Size(columns, rows), 2);
            var terminal =
                new AttachedTerminal(vt.id(), vt.frontendId(), pid, vts.frontendIo(vt.frontendId()));
            terminals.add(terminal);
            stdin.add(vts.processIo(vt.id(), pid).in());
            return terminal;
          }

          @Override
          public void frontendLost(long frontendId) {
            vts.lost(frontendId);
            super.frontendLost(frontendId);
          }
        };

    ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
    try (Socket peer = new Socket();
        PrintStream diag = new PrintStream(diagnostics, true, StandardCharsets.UTF_8);
        AwtermFrontendProvider provider =
            new AwtermFrontendProvider(host, Path.of(System.getProperty("java.home")), tmp, diag)) {
      AwtermFrontendProvider.SidecarLauncher launcher =
          (port, token) -> {
            peer.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            AwtermFrameCodec.writeFrame(
                new DataOutputStream(peer.getOutputStream()),
                AwtermFrameCodec.HELLO,
                0L,
                encodeHello(AwtermFrameCodec.PROTOCOL_VERSION, token));
            return null;
          };
      long slow = provider.openWindowWithLauncher("Slow", 80, 24, launcher);
      long fast = provider.openWindowWithLauncher("Fast", 80, 24, launcher);
      var stalled = terminals.get(0);
      var sibling = terminals.get(1);
      DataOutputStream out = new DataOutputStream(peer.getOutputStream());

      // Reading one byte proves the write reached VTS. Three remaining bytes cannot
      // fit in the two-byte pipe, keeping the first window's writer blocked.
      byte[] paste = {65, 66, 67, 68};
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, slow, paste);
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(65, stdin.get(0).read()));
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.INTERRUPT, fast, null);
      waitUntil(
          () -> interruptedPid.get() == sibling.rootPid(), 5_000, "Sibling interrupt blocked by full VT");
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, fast, new byte[] {42});
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, fast, new byte[] {43});
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> assertArrayEquals(new byte[] {42, 43}, stdin.get(1).readNBytes(2)));
      assertEquals(2, provider.activeSessionCount());

      // Ctrl-C on the blocked VT cancels the unfinished paste and queued keystrokes.
      // Simulate the shell's reset and verify only the next keystroke follows Ctrl-C.
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, slow, new byte[] {69});
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.INTERRUPT, slow, null);
      waitUntil(() -> interruptedPid.get() == stalled.rootPid(), 5_000, "Blocked VT missed Ctrl-C");
      vts.resetInput(stalled.terminalId(), stalled.rootPid());
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, slow, new byte[] {70});
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> assertArrayEquals(new byte[] {3, 70}, stdin.get(0).readNBytes(2)));

      // Exhaust the blocked window's 64-frame queue. Only that frontend should be lost.
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, slow, paste);
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(65, stdin.get(0).read()));
      for (int i = 0; i < 65; i++) {
        AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, slow, new byte[] {5});
      }
      waitUntil(() -> host.lostFrontendIds.size() == 1, 5_000, "Blocked VT was not reclaimed");
      assertTrue(diagnostics.toString(StandardCharsets.UTF_8).contains("AWTERM_INPUT_OVERFLOW"));
      assertEquals(List.of(stalled.frontendId()), host.lostFrontendIds);
      assertEquals(1, vts.attachedCount());
      assertEquals(1, provider.activeSessionCount());
      AwtermFrameCodec.writeFrame(out, AwtermFrameCodec.PTY_IN, fast, new byte[] {44});
      assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(44, stdin.get(1).read()));
    } finally {
      vts.shutdownCompleted();
    }
  }

  @Test
  void awtermLastWindowContinueAndShutdownDecision(@TempDir Path tmp) throws Exception {
    ByteArrayOutputStream consoleBuf = new ByteArrayOutputStream();
    try (JVK kernel = startHostJvk(tmp, consoleBuf)) {
      FrontendHost host = realHostBridge(kernel, tmp);
      PrintStream diag = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

      AtomicReference<DataInputStream> sinRef = new AtomicReference<>();
      AtomicReference<DataOutputStream> soutRef = new AtomicReference<>();
      CountDownLatch connected = new CountDownLatch(1);
      AwtermFrontendProvider.SidecarLauncher fakeSidecar =
          (port, token) -> {
            Thread t =
                new Thread(
                    () -> {
                      try {
                        Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
                        DataInputStream in =
                            new DataInputStream(new BufferedInputStream(s.getInputStream()));
                        DataOutputStream out =
                            new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                        AwtermFrameCodec.writeFrame(
                            out,
                            AwtermFrameCodec.HELLO,
                            0L,
                            encodeHello(AwtermFrameCodec.PROTOCOL_VERSION, token));
                        assertEquals(AwtermFrameCodec.HELLO_OK, AwtermFrameCodec.readFrame(in).type());
                        sinRef.set(in);
                        soutRef.set(out);
                        connected.countDown();
                      } catch (IOException ignored) {
                      }
                    });
            t.setDaemon(true);
            t.start();
            return null;
          };

      try (AwtermFrontendProvider provider =
          new AwtermFrontendProvider(
              host, Path.of(System.getProperty("java.home")), tmp, diag)) {
        long sid = provider.openWindowWithLauncher("LastWin", 80, 24, fakeSidecar);
        assertTrue(connected.await(5, TimeUnit.SECONDS));

        // Detach initial Host Console so sid becomes the LAST attached frontend.
        long initialFrontendId = kernel.initialTerminal().terminal().frontendId();
        host.frontendLost(initialFrontendId);
        waitUntil(
            () -> kernel.terminals().attachedCount() == 1,
            5_000,
            "Only sidecar window should remain attached");

        DataInputStream sin = sinRef.get();
        DataOutputStream sout = soutRef.get();
        ByteArrayOutputStream ptyOut = new ByteArrayOutputStream();
        AtomicLong closeToken = new AtomicLong(-1L);
        AtomicReference<Boolean> decideAck = new AtomicReference<>();
        CountDownLatch gotToken = new CountDownLatch(1);
        CountDownLatch gotAck = new CountDownLatch(1);
        AtomicReference<Throwable> readerErr = new AtomicReference<>();
        List<Byte> seenTypes = new CopyOnWriteArrayList<>();
        Thread reader =
            new Thread(
                () -> {
                  try {
                    while (true) {
                      AwtermFrameCodec.Frame f = AwtermFrameCodec.readFrame(sin);
                      seenTypes.add(f.type());
                      if (f.type() == AwtermFrameCodec.PTY_OUT) {
                        synchronized (ptyOut) {
                          ptyOut.write(f.payload());
                        }
                      } else if (f.type() == AwtermFrameCodec.CLOSE_TOKEN) {
                        closeToken.set(AwtermFrameCodec.getLong(f.payload(), 0));
                        gotToken.countDown();
                      } else if (f.type() == AwtermFrameCodec.DECIDE_ACK) {
                        decideAck.set(f.payload().length > 0 && f.payload()[0] != 0);
                        gotAck.countDown();
                      }
                    }
                  } catch (Throwable err) {
                    readerErr.set(err);
                  }
                });
        reader.setDaemon(true);
        reader.start();

        // Request close on last window -> must return positive decision token.
        AwtermFrameCodec.writeFrame(sout, AwtermFrameCodec.REQUEST_CLOSE, sid, null);
        assertTrue(
            gotToken.await(5, TimeUnit.SECONDS),
            "Timed out waiting for CLOSE_TOKEN; seenTypes="
                + seenTypes
                + ", readerErr="
                + readerErr.get()
                + ", activeSessions="
                + provider.activeSessionCount()
                + ", attachedCount="
                + kernel.terminals().attachedCount());
        long token = closeToken.get();
        assertTrue(token > 0, "Last window close must require decision (positive token), got: " + token);

        // Choose CONTINUE -> window, VT, and shell MUST remain alive and usable.
        AwtermFrameCodec.writeFrame(
            sout,
            AwtermFrameCodec.DECIDE_CLOSE,
            sid,
            encodeDecideClose(token, false));
        assertTrue(gotAck.await(5, TimeUnit.SECONDS));
        assertEquals(Boolean.TRUE, decideAck.get());
        assertEquals(1, provider.activeSessionCount());
        assertEquals(1, kernel.terminals().attachedCount());

        // Verify shell is still alive after Continue.
        AwtermFrameCodec.writeFrame(
            sout,
            AwtermFrameCodec.PTY_IN,
            sid,
            "echo AFTER_CONTINUE_OK\n".getBytes(StandardCharsets.UTF_8));
        waitUntil(
            () -> {
              synchronized (ptyOut) {
                return ptyOut.toString(StandardCharsets.UTF_8).contains("AFTER_CONTINUE_OK");
              }
            },
            5_000,
            "Shell must remain interactive after Continue");
      }
      var stopped = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(stopped.complete());
    }
  }

  // ---- F3/F4 Xterm Web Frontend Security & Lifecycle Tests ----

  @Test
  void browserOpensOnceAndRoutesLaterRequestsToThePage(@TempDir Path tmp) throws Exception {
    var console = new ByteArrayOutputStream();
    Path browser = tmp.resolve("browser");
    var keepAliveOut = new java.io.PipedOutputStream();
    var keepAliveIn = new java.io.PipedInputStream(keepAliveOut);
    FrontendHost liveHost =
        new FrontendHost() {
          private final AtomicLong seq = new AtomicLong(100L);

          @Override
          public AttachedTerminal openTerminal(int columns, int rows) {
            long id = seq.getAndIncrement();
            return new AttachedTerminal(
                id,
                id,
                id,
                new org.espressh.vts.FrontendIo() {
                  @Override
                  public OutputStream input() {
                    return OutputStream.nullOutputStream();
                  }

                  @Override
                  public InputStream output() {
                    return keepAliveIn;
                  }

                  @Override
                  public void interrupt() {}

                  @Override
                  public void resize(int columns, int rows) {}
                });
          }

          @Override
          public VirtualTerminalService.CloseIntent requestClose(long frontendId) {
            return new VirtualTerminalService.CloseIntent(
                0L, frontendId, VirtualTerminalService.CloseResult.STOP_FOREGROUND, List.of());
          }

          @Override
          public void completeNormalClose(VirtualTerminalService.CloseIntent intent) {}

          @Override
          public void decideClose(VirtualTerminalService.CloseIntent intent, boolean shutdown) {}

          @Override
          public void frontendLost(long frontendId) {}
        };
    try (keepAliveOut;
        keepAliveIn;
        var provider = new XtermFrontendProvider(liveHost, new PrintStream(console), true, browser)) {
      assertThrows(IOException.class, () -> provider.openWindow("Web", 80, 24));
      assertEquals(0, console.size());
      Files.createSymbolicLink(browser, Path.of("/usr/bin/true"));
      String first = openWebWindow(provider, console);
      Files.delete(browser);
      String second = openWebWindow(provider, console);
      HttpResp paired = pair(provider, first);
      int port = provider.boundPort();
      String authority = "127.0.0.1:" + port;
      String origin = "http://" + authority;
      String cookie = paired.setCookie.split(";")[0];
      HttpResp ticket = httpRaw(port, "POST", "/api/ws-ticket", authority, origin, cookie, "");
      try (var ws = WsClient.connect(port, origin)) {
        ws.sendText("{\"type\":\"auth\",\"ticket\":\"" + extractJson(ticket.body, "ticket") + "\"}");
        assertTrue(ws.readText().contains("ready"));
        // Pre-connect second request is converted to an auto-connect tab (no second pairing needed).
        String secondTabMsg = ws.readText();
        assertTrue(secondTabMsg.contains("\"new_tab\"") && secondTabMsg.contains("\"auto\":true"));
        assertEquals(401, pair(provider, second).status, "Converted pre-connect code must be consumed");

        // Third request while connected opens an auto-connect tab without emitting a new pairing code.
        console.reset();
        provider.openWindow("Web", 80, 24);
        String thirdConsole = console.toString(StandardCharsets.UTF_8);
        assertTrue(thirdConsole.contains("XTERM_TAB_OPENED:"), "Expected XTERM_TAB_OPENED: " + thirdConsole);
        assertFalse(thirdConsole.contains("XTERM_PAIRING_CODE:"), "Connected browser must not ask for new code");
        String thirdTabMsg = ws.readText();
        assertTrue(thirdTabMsg.contains("\"new_tab\"") && thirdTabMsg.contains("\"auto\":true"));

        // Existing paired cookie can obtain tickets for second and third tabs, but NOT a 4th unauthorized tab.
        assertEquals(200, httpRaw(port, "POST", "/api/ws-ticket", authority, origin, cookie, "").status);
        assertEquals(200, httpRaw(port, "POST", "/api/ws-ticket", authority, origin, cookie, "").status);
        assertEquals(403, httpRaw(port, "POST", "/api/ws-ticket", authority, origin, cookie, "").status);
      }
      // Once all browser terminals disconnect, the session cookie is revoked (next openWindow re-pairs).
      waitUntil(() -> provider.activeSessionCount() == 0, 5_000, "WebSocket session should close");
      assertEquals(401, httpRaw(port, "POST", "/api/ws-ticket", authority, origin, cookie, "").status);
    }
  }

  private static String openWebWindow(XtermFrontendProvider provider, ByteArrayOutputStream console)
      throws IOException {
    console.reset();
    provider.openWindow("Web", 80, 24);
    var match = java.util.regex.Pattern.compile("(?m)^XTERM_PAIRING_CODE: ([A-Z2-9]{8}) ")
        .matcher(console.toString(StandardCharsets.UTF_8));
    assertTrue(match.find(), "Expected one-time code on the Host Console");
    return match.group(1);
  }

  private static HttpResp pair(XtermFrontendProvider provider, String code) throws IOException {
    int port = provider.boundPort();
    String host = "127.0.0.1:" + port;
    return httpRaw(port, "POST", "/api/pair", host, "http://" + host, null,
        "{\"code\":\"" + code + "\"}");
  }

  @Test
  void xtermTwoPendingWindowsCanPairInEitherOrder() throws Exception {
    var host = new RecordingFrontendHost();
    var console = new ByteArrayOutputStream();
    try (var provider = new XtermFrontendProvider(
        host, new PrintStream(console), true, null, 60_000, 30_000, 1)) {
      for (boolean newestFirst : new boolean[] {false, true}) {
        String first = openWebWindow(provider, console);
        String url = provider.baseUrl();
        String second = openWebWindow(provider, console);
        assertEquals(url, provider.baseUrl());
        assertFalse(first.equals(second));
        String a = newestFirst ? second : first;
        String b = newestFirst ? first : second;
        var one = pair(provider, a);
        assertEquals(200, one.status);
        assertEquals(401, pair(provider, a).status);
        var two = pair(provider, b);
        assertEquals(200, two.status, "A replay must not lock out the other code");
        assertFalse(one.setCookie.equals(two.setCookie));
        assertEquals(401, pair(provider, b).status);
      }
      assertEquals(0, host.openCount.get(), "Pairing alone must not allocate a VT");
    }
  }

  @Test
  void xtermEachCodeExpiresAndCountsGuessesFromItsOwnIssueTime() throws Exception {
    var host = new RecordingFrontendHost();
    var console = new ByteArrayOutputStream();
    var now = new AtomicLong();
    try (var provider = new XtermFrontendProvider(
        host, new PrintStream(console), true, null, 120_000, 30_000, 2, now::get)) {
      String first = openWebWindow(provider, console);
      now.set(60_000);
      String second = openWebWindow(provider, console);
      now.set(120_000);
      assertEquals(401, pair(provider, first).status);
      assertEquals(200, pair(provider, second).status);

      String third = openWebWindow(provider, console);
      assertEquals(401, pair(provider, "00000000").status);
      String fourth = openWebWindow(provider, console);
      assertEquals(401, pair(provider, "00000000").status);
      assertEquals(401, pair(provider, third).status, "Issuing a code must not reset older budgets");
      assertEquals(200, pair(provider, fourth).status);
      assertEquals(0, host.openCount.get());
    }
  }

  @Test
  void xtermPendingLimitPreservesLiveCodesAndReclaimsSpentAndExpiredSlots() throws Exception {
    var host = new RecordingFrontendHost();
    var console = new ByteArrayOutputStream();
    var now = new AtomicLong();
    try (var provider = new XtermFrontendProvider(
        host, new PrintStream(console), true, null, 120_000, 30_000, 5, now::get)) {
      String first = openWebWindow(provider, console);
      for (int i = 1; i < 64; i++) openWebWindow(provider, console);
      assertThrows(IOException.class, () -> provider.openWindow("Full", 80, 24));
      assertEquals(200, pair(provider, first).status);
      String replacement = openWebWindow(provider, console);
      now.set(120_000);
      assertEquals(401, pair(provider, replacement).status);
      assertEquals(200, pair(provider, openWebWindow(provider, console)).status);
      assertEquals(0, host.openCount.get());
    }
  }

  @Test
  void xtermSecurityOriginHostAndAuthRejectionAllocateZeroVts() throws Exception {
    RecordingFrontendHost host = new RecordingFrontendHost();
    ByteArrayOutputStream consoleBuf = new ByteArrayOutputStream();
    PrintStream consolePs = new PrintStream(consoleBuf, true, StandardCharsets.UTF_8);

    // Non-interactive console must refuse openWindow.
    try (XtermFrontendProvider nonInteractive =
        new XtermFrontendProvider(host, consolePs, false, null)) {
      assertFalse(nonInteractive.isAvailable());
      assertThrows(IOException.class, () -> nonInteractive.openWindow("Web", 80, 24));
      assertEquals(0, host.openCount.get());
    }

    // Interactive console with fast TTL & 3 max attempts.
    try (XtermFrontendProvider provider =
        new XtermFrontendProvider(host, consolePs, true, null, 60_000L, 60_000L, 3)) {
      String code = openWebWindow(provider, consoleBuf);
      int port = provider.boundPort();
      assertFalse(provider.baseUrl().contains(code), "Launch URL must never carry pairing code");

      // 1. Bad Host header -> 403
      HttpResp badHost = httpRaw(port, "GET", "/", "evil.local:" + port, null, null, "");
      assertEquals(403, badHost.status);

      // 2. Missing/wrong Origin on POST /api/pair -> 403
      HttpResp badOrigin =
          httpRaw(
              port,
              "POST",
              "/api/pair",
              "127.0.0.1:" + port,
              "http://evil.local",
              null,
              "{\"code\":\"" + code + "\"}");
      assertEquals(403, badOrigin.status);

      // 3. Query string on /ws (e.g. ?ticket=...) -> 400
      HttpResp queryWs =
          httpRaw(
              port,
              "GET",
              "/ws?ticket=abc",
              "127.0.0.1:" + port,
              "http://127.0.0.1:" + port,
              null,
              "");
      assertEquals(400, queryWs.status);

      // 4. Wrong pairing code -> 401
      HttpResp wrongCode =
          httpRaw(
              port,
              "POST",
              "/api/pair",
              "127.0.0.1:" + port,
              "http://127.0.0.1:" + port,
              null,
              "{\"code\":\"WRONG999\"}");
      assertEquals(401, wrongCode.status);

      // 5. Concurrent pairing code exchange -> at most 1 winner (atomic consumption)
      String otherWindow = openWebWindow(provider, consoleBuf);
      var pool = Executors.newFixedThreadPool(4);
      try {
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<HttpResp>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
          tasks.add(
              () -> {
                start.await();
                return httpRaw(
                    port,
                    "POST",
                    "/api/pair",
                    "127.0.0.1:" + port,
                    "http://127.0.0.1:" + port,
                    null,
                    "{\"code\":\"" + code + "\"}");
              });
        }
        List<Future<HttpResp>> futures = new ArrayList<>();
        for (var task : tasks) futures.add(pool.submit(task));
        start.countDown();
        int winners = 0;
        String cookie = null;
        for (var f : futures) {
          HttpResp r = f.get(5, TimeUnit.SECONDS);
          if (r.status == 200) {
            winners++;
            cookie = r.setCookie;
          }
        }
        assertEquals(1, winners, "Pairing code must be atomically single-use under concurrency");
        assertEquals(200, pair(provider, otherWindow).status,
            "Concurrent replays must not invalidate another window's code");
        assertNotNull(cookie);
        assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"));
        String sidCookie = cookie.split(";")[0];

        // 6. Unauthenticated /api/ws-ticket -> 401
        HttpResp unauthTicket =
            httpRaw(
                port,
                "POST",
                "/api/ws-ticket",
                "127.0.0.1:" + port,
                "http://127.0.0.1:" + port,
                null,
                "");
        assertEquals(401, unauthTicket.status);

        // 7. Wrong WS ticket on /ws first frame -> rejected, 0 VTs allocated
        try (WsClient wsBad = WsClient.connect(port, "http://127.0.0.1:" + port)) {
          wsBad.sendText("{\"type\":\"auth\",\"ticket\":\"deadbeef\",\"cols\":80,\"rows\":24}");
          String reply = wsBad.readText();
          assertTrue(reply.contains("\"error\""), "Expected auth error, got: " + reply);
        }
        assertEquals(0, host.openCount.get(), "Invalid WS ticket must allocate 0 VTs");

        // 8. Concurrent WS ticket replay -> at most 1 VT allocated
        HttpResp ticketResp =
            httpRaw(
                port,
                "POST",
                "/api/ws-ticket",
                "127.0.0.1:" + port,
                "http://127.0.0.1:" + port,
                sidCookie,
                "");
        assertEquals(200, ticketResp.status);
        String ticket = extractJson(ticketResp.body, "ticket");
        assertNotNull(ticket);

        CountDownLatch wsStart = new CountDownLatch(1);
        List<Future<Boolean>> wsFutures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
          wsFutures.add(
              pool.submit(
                  () -> {
                    wsStart.await();
                    try (WsClient ws = WsClient.connect(port, "http://127.0.0.1:" + port)) {
                      ws.sendText(
                          "{\"type\":\"auth\",\"ticket\":\"" + ticket + "\",\"cols\":80,\"rows\":24}");
                      String msg = ws.readText();
                      return msg != null && msg.contains("\"ready\"");
                    }
                  }));
        }
        wsStart.countDown();
        int readyCount = 0;
        for (var f : wsFutures) {
          if (f.get(5, TimeUnit.SECONDS)) readyCount++;
        }
        assertEquals(1, readyCount, "Single-use WS ticket must allow exactly 1 session");
        assertEquals(1, host.openCount.get(), "Concurrent WS ticket replay must allocate only 1 VT");
      } finally {
        pool.shutdownNow();
      }
    }
  }

  @Test
  void xtermPageLoadsOnlyBundledAssetsBeforePairing() throws Exception {
    RecordingFrontendHost host = new RecordingFrontendHost();
    try (var provider = new XtermFrontendProvider(host, System.err, true, null)) {
      provider.ensureServerStarted();
      int port = provider.boundPort();
      String authority = "127.0.0.1:" + port;
      HttpResp page = httpRaw(port, "GET", "/", authority, null, null, "");
      assertEquals(200, page.status);
      for (String path : List.of("/vendor/xterm.js", "/vendor/xterm.css", "/vendor/addon-fit.js",
          "/terminal.js", "/terminal.css")) {
        assertTrue(page.body.contains("\"" + path + "\""), path);
        HttpResp asset = httpRaw(port, "GET", path, authority, null, null, "");
        assertEquals(200, asset.status, path);
        assertFalse(asset.body.isBlank(), path);
      }
      assertEquals(403, httpRaw(port, "GET", "/vendor/xterm.js", "invalid", null, null, "").status);
      assertEquals(404, httpRaw(port, "GET", "/vendor/../terminal.js", authority, null, null, "").status);
      assertEquals(0, host.openCount.get());
    }
  }

  @Test
  void xtermEndToEndInteractiveAndDisconnectCleanup(@TempDir Path tmp) throws Exception {
    Files.writeString(tmp.resolve("sample.txt"), "XTERM_E2E_OK 測試\n");
    ByteArrayOutputStream consoleBuf = new ByteArrayOutputStream();
    try (JVK kernel = startHostJvk(tmp, consoleBuf)) {
      FrontendHost host = realHostBridge(kernel, tmp);
      var diagnostics = new ByteArrayOutputStream();
      PrintStream diag = new PrintStream(diagnostics, true, StandardCharsets.UTF_8);
      try (XtermFrontendProvider provider = new XtermFrontendProvider(host, diag, true, null)) {
        String code = openWebWindow(provider, diagnostics);
        int port = provider.boundPort();
        String origin = "http://127.0.0.1:" + port;

        HttpResp pair =
            httpRaw(port, "POST", "/api/pair", "127.0.0.1:" + port, origin, null, "{\"code\":\"" + code + "\"}");
        assertEquals(200, pair.status);
        String cookie = pair.setCookie.split(";")[0];

        HttpResp tick = httpRaw(port, "POST", "/api/ws-ticket", "127.0.0.1:" + port, origin, cookie, "");
        assertEquals(200, tick.status);
        String ticket = extractJson(tick.body, "ticket");

        try (WsClient ws = WsClient.connect(port, origin)) {
          ws.sendText("{\"type\":\"auth\",\"ticket\":\"" + ticket + "\",\"cols\":80,\"rows\":24}");
          String ready = ws.readText();
          assertTrue(ready.contains("\"ready\""), "Expected ready frame, got: " + ready);
          assertEquals(1, provider.activeSessionCount());
          assertEquals(2, kernel.terminals().attachedCount());

          ws.sendText("{\"type\":\"resize\",\"cols\":100,\"rows\":30}");
          // Exercise the browser's base64 input path with a large paste. The expected
          // output occurs only in the file, never in the terminal's input echo.
          String input = "cat" + " ".repeat(4096) + "sample.txt\r";
          String data = Base64.getEncoder().encodeToString(input.getBytes(StandardCharsets.UTF_8));
          ws.sendText("{\"type\":\"input_b64\",\"data\":\"" + data + "\"}");

          ByteArrayOutputStream collected = new ByteArrayOutputStream();
          String expected = "XTERM_E2E_OK 測試";
          long deadline = System.currentTimeMillis() + 5_000;
          while (System.currentTimeMillis() < deadline && !collected.toString(StandardCharsets.UTF_8).contains(expected)) {
            String msg = ws.readText();
            if (msg == null) break;
            if (msg.contains("\"output_b64\"")) {
              String b64 = extractJson(msg, "data");
              if (b64 != null) {
                collected.writeBytes(Base64.getDecoder().decode(b64));
              }
            }
          }
          assertTrue(
              collected.toString(StandardCharsets.UTF_8).contains(expected),
              "Expected UTF-8 file contents from the web terminal");
        }

        // After WebSocket drops, VTS frontend must be reclaimed immediately while Console remains.
        waitUntil(
            () -> provider.activeSessionCount() == 0 && kernel.terminals().attachedCount() == 1,
            5_000,
            "WebSocket disconnect must reclaim VT immediately");
      }
      var stopped = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(stopped.complete());
    }
  }

  @Test
  void optionalDistributionMissingAwtermIsGracefullyUnavailable(@TempDir Path tmp) {
    RecordingFrontendHost host = new RecordingFrontendHost();
    PrintStream diag = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    try (AwtermFrontendProvider provider =
        new AwtermFrontendProvider(
            host, Path.of(System.getProperty("java.home")), tmp.resolve("AWTerm"), diag)) {
      assertFalse(provider.isAvailable());
      assertThrows(IOException.class, () -> provider.openWindow("Missing", 80, 24));
      assertEquals(0, host.openCount.get());
    }
  }

  @Test
  void eshBuiltinsAwtermXtermAndShareLayoutResolution(@TempDir Path tmp) throws Exception {
    // 1. Verify share/awterm/ preferred over legacy AWTerm/, with fallback when share/awterm absent.
    Path fakeJar = tmp.resolve("espressh.jar");
    Files.writeString(fakeJar, "");
    Path legacyDir = tmp.resolve("AWTerm");
    Files.createDirectories(legacyDir);
    Files.writeString(legacyDir.resolve("awterm.jar"), "");
    assertEquals(legacyDir.toAbsolutePath().normalize(), TestJvkHelper.resolveAwtermDir(fakeJar));
    Path shareDir = tmp.resolve("share").resolve("awterm");
    Files.createDirectories(shareDir);
    Files.writeString(shareDir.resolve("awterm.jar"), "");
    assertEquals(shareDir.toAbsolutePath().normalize(), TestJvkHelper.resolveAwtermDir(fakeJar));

    // 2. Verify interactive esh built-ins awterm / xterm delegate through JVK's shell-only opener
    //    and reject extra arguments or pipelines.
    ByteArrayOutputStream consoleBuf = new ByteArrayOutputStream();
    CopyOnWriteArrayList<String> opened = new CopyOnWriteArrayList<>();
    try (JVK kernel = startHostJvk(tmp, consoleBuf)) {
      TestJvkHelper.setFrontendOpener(
          kernel,
          id -> {
            opened.add(id);
            return id + ": opened-in-test";
          });
      var attached = realHostBridge(kernel, tmp).openTerminal(80, 24);
      ByteArrayOutputStream vtOut = new ByteArrayOutputStream();
      Thread drain =
          new Thread(
              () -> {
                try {
                  byte[] buf = new byte[4096];
                  int n;
                  while ((n = attached.io().output().read(buf)) >= 0) {
                    if (n > 0) {
                      synchronized (vtOut) {
                        vtOut.write(buf, 0, n);
                      }
                    }
                  }
                } catch (IOException ignored) {
                }
              });
      drain.setDaemon(true);
      drain.start();
      attached
          .io()
          .input()
          .write(
              "awterm\nxterm\nawterm extra\nxterm | cat\necho BUILTIN_\"DONE\"\n"
                  .getBytes(StandardCharsets.UTF_8));
      attached.io().input().flush();
      waitUntil(
          () -> {
            synchronized (vtOut) {
              return vtOut.toString(StandardCharsets.UTF_8).contains("BUILTIN_DONE");
            }
          },
          5_000,
          "Expected BUILTIN_DONE in terminal output");
      String out;
      synchronized (vtOut) {
        out = vtOut.toString(StandardCharsets.UTF_8);
      }
      assertEquals(List.of("awterm", "xterm"), opened, "Terminal output was:\n" + out);
      assertTrue(out.contains("awterm: opened-in-test"), "Missing awterm reply: " + out);
      assertTrue(out.contains("xterm: opened-in-test"), "Missing xterm reply: " + out);
      assertTrue(out.contains("Usage: awterm"), "Extra arg should fail with Usage: " + out);
      assertTrue(
          out.contains("Shell builtin cannot be used in a pipeline"),
          "Pipeline with xterm builtin should be rejected: " + out);
      var stopped = kernel.requestShutdown(Duration.ofSeconds(10)).get();
      assertTrue(stopped.complete());
    }
  }

  // ---- Minimal HTTP & WebSocket test clients ----

  private record HttpResp(int status, String setCookie, String body) {}

  private static HttpResp httpRaw(
      int port, String method, String path, String hostHeader, String origin, String cookie, String body)
      throws IOException {
    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
      s.setSoTimeout(5_000);
      byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
      StringBuilder req = new StringBuilder();
      req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
      req.append("Host: ").append(hostHeader).append("\r\n");
      if (origin != null) req.append("Origin: ").append(origin).append("\r\n");
      if (cookie != null) req.append("Cookie: ").append(cookie).append("\r\n");
      req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
      req.append("Connection: close\r\n\r\n");
      OutputStream out = s.getOutputStream();
      out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
      if (bodyBytes.length > 0) out.write(bodyBytes);
      out.flush();

      byte[] raw = s.getInputStream().readAllBytes();
      String text = new String(raw, StandardCharsets.UTF_8);
      int split = text.indexOf("\r\n\r\n");
      String head = split >= 0 ? text.substring(0, split) : text;
      String respBody = split >= 0 ? text.substring(split + 4) : "";
      String[] lines = head.split("\r\n");
      int status = Integer.parseInt(lines[0].split(" ")[1]);
      String setCookie = null;
      for (int i = 1; i < lines.length; i++) {
        if (lines[i].toLowerCase(java.util.Locale.ROOT).startsWith("set-cookie:")) {
          setCookie = lines[i].substring("set-cookie:".length()).trim();
        }
      }
      return new HttpResp(status, setCookie, respBody);
    }
  }

  private static final class WsClient implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    private WsClient(Socket socket, InputStream in, OutputStream out) {
      this.socket = socket;
      this.in = in;
      this.out = out;
    }

    static WsClient connect(int port, String origin) throws IOException {
      Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
      s.setSoTimeout(5_000);
      byte[] keyBytes = new byte[16];
      RANDOM.nextBytes(keyBytes);
      String key = Base64.getEncoder().encodeToString(keyBytes);
      String req =
          "GET /ws HTTP/1.1\r\n"
              + "Host: 127.0.0.1:"
              + port
              + "\r\n"
              + "Origin: "
              + origin
              + "\r\n"
              + "Upgrade: websocket\r\n"
              + "Connection: Upgrade\r\n"
              + "Sec-WebSocket-Key: "
              + key
              + "\r\n"
              + "Sec-WebSocket-Version: 13\r\n\r\n";
      OutputStream out = new BufferedOutputStream(s.getOutputStream());
      out.write(req.getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      InputStream in = new BufferedInputStream(s.getInputStream());
      ByteArrayOutputStream hdr = new ByteArrayOutputStream();
      int state = 0;
      while (true) {
        int b = in.read();
        if (b < 0) throw new IOException("EOF during WS handshake");
        hdr.write(b);
        if (state == 0 && b == '\r') state = 1;
        else if (state == 1 && b == '\n') state = 2;
        else if (state == 2 && b == '\r') state = 3;
        else if (state == 3 && b == '\n') break;
        else state = (b == '\r') ? 1 : 0;
      }
      String respHead = hdr.toString(StandardCharsets.ISO_8859_1);
      if (!respHead.startsWith("HTTP/1.1 101")) {
        s.close();
        throw new IOException("WS handshake rejected: " + respHead);
      }
      return new WsClient(s, in, out);
    }

    void sendText(String text) throws IOException {
      byte[] payload = text.getBytes(StandardCharsets.UTF_8);
      byte[] mask = new byte[4];
      RANDOM.nextBytes(mask);
      out.write(0x81);
      if (payload.length < 126) {
        out.write(0x80 | payload.length);
      } else {
        out.write(0x80 | 126);
        out.write((payload.length >>> 8) & 0xFF);
        out.write(payload.length & 0xFF);
      }
      out.write(mask);
      for (int i = 0; i < payload.length; i++) {
        out.write(payload[i] ^ mask[i & 3]);
      }
      out.flush();
    }

    String readText() throws IOException {
      int b0 = in.read();
      if (b0 < 0) return null;
      int b1 = in.read();
      if (b1 < 0) return null;
      int opcode = b0 & 0x0F;
      int len = b1 & 0x7F;
      DataInputStream dis = new DataInputStream(in);
      if (len == 126) len = dis.readUnsignedShort();
      byte[] payload = new byte[len];
      if (len > 0) dis.readFully(payload);
      if (opcode == 0x8) return null;
      return new String(payload, StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }
  }

  private static String extractJson(String json, String key) {
    var m =
        java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
    return m.find() ? m.group(1) : null;
  }

  private static String readBuf(Map<Long, ByteArrayOutputStream> map, long sid) {
    ByteArrayOutputStream b = map.get(sid);
    return b == null ? "" : b.toString(StandardCharsets.UTF_8);
  }

  private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs, String msg)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (cond.getAsBoolean()) return;
      Thread.sleep(25);
    }
    assertTrue(cond.getAsBoolean(), msg);
  }
}

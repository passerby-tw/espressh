package org.espressh.runtime.frontend;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.espressh.core.VirtualTerminalService;

/**
 * Core-side Host infrastructure provider for the {@code AWTerm} Host Mode sidecar JVM.
 *
 * <ul>
 *   <li>Zero Maven compile/runtime dependency on {@code AWTerm}; discovers {@code
 *       share/awterm/awterm.jar} and {@code share/awterm/api/jvk-api.jar} at runtime.
 *   <li>Binds {@code 127.0.0.1:0}, delivers a 32-byte one-time token strictly via dedicated child
 *       {@code stdin} (never argv, env, or logs), atomically consumes the token and closes the
 *       listener upon {@code HELLO}.
 *   <li>Lazily launches at most one sidecar JVM per Core to multiplex N terminal windows.
 *   <li>On sidecar EOF/crash, marks all affected sessions as {@link FrontendHost#frontendLost}
 *       without interpreting EOF as user consent to shut down.
 * </ul>
 */
public final class AwtermFrontendProvider implements FrontendProvider {
  private static final int HANDSHAKE_TIMEOUT_MS = 10_000;
  private static final int PTY_READ_CHUNK = 16_384;
  // At most 4 MiB queued per window at the codec's maximum frame size.
  private static final int MAX_INPUT_FRAMES = 64;
  private static final byte[] INTERRUPT_MARKER = new byte[0];
  private static final SecureRandom RANDOM = new SecureRandom();

  private final FrontendHost host;
  private final Path hostJavaHome;
  private final Path awtermDir;
  private final PrintStream diagnostics;
  private final AtomicLong nextSessionId = new AtomicLong(1L);
  private final AtomicLong nextConnectionGen = new AtomicLong(1L);
  private final ConcurrentHashMap<Long, SessionBridge> sessions = new ConcurrentHashMap<>();
  private final Object sidecarLock = new Object();

  private volatile boolean closed;
  private volatile ActiveSidecar activeSidecar;

  private static final class ActiveSidecar {
    final long generation;
    final Process process;
    final Socket socket;
    final DataInputStream in;
    final DataOutputStream out;
    final AtomicBoolean lostHandled = new AtomicBoolean();

    ActiveSidecar(long generation, Process process, Socket socket) throws IOException {
      this.generation = generation;
      this.process = process;
      this.socket = socket;
      this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
      this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
    }
  }

  private final class SessionBridge {
    final long sessionId;
    final ActiveSidecar sidecar;
    final FrontendHost.AttachedTerminal attached;
    final ArrayBlockingQueue<byte[]> input = new ArrayBlockingQueue<>(MAX_INPUT_FRAMES);
    final Thread writer;
    volatile boolean finished;
    VirtualTerminalService.CloseIntent pendingIntent;

    SessionBridge(long sessionId, ActiveSidecar sidecar, FrontendHost.AttachedTerminal attached) {
      this.sessionId = sessionId;
      this.sidecar = sidecar;
      this.attached = attached;
      writer = new Thread(this::pumpInput, "awterm-pty-in-" + sessionId);
      writer.setDaemon(true);
    }

    synchronized boolean finish() {
      if (finished) return false;
      finished = true;
      sessions.remove(sessionId, this);
      input.clear();
      // Wake both queue.take() and a VTS write blocked in echo or stdin.
      if (Thread.currentThread() != writer) writer.interrupt();
      return true;
    }

    void lost(boolean notifySidecar) {
      if (!finish()) return;
      host.frontendLost(attached.frontendId());
      if (notifySidecar) sendClose();
    }

    void sendClose() {
      try {
        AwtermFrameCodec.writeFrame(sidecar.out, AwtermFrameCodec.CLOSE_SESSION, sessionId, null);
      } catch (IOException ignored) {
        // The sidecar may already be gone.
      }
    }

    void interruptInput() {
      // Discard unsent input and wake a writer blocked in VTS. The same writer must
      // deliver Ctrl-C before the next bytes, otherwise a stale write can race resetInput.
      input.clear();
      writer.interrupt();
      input.add(INTERRUPT_MARKER);
    }

    private void pumpInput() {
      try {
        OutputStream sink = attached.io().input();
        while (!finished) {
          try {
            byte[] bytes = input.take();
            if (finished) break;
            if (bytes == INTERRUPT_MARKER) {
              attached.io().interrupt();
            } else {
              sink.write(bytes);
              sink.flush();
            }
          } catch (InterruptedException wakeup) {
            // Recheck finish() or take the pending interrupt marker.
          } catch (InterruptedIOException wakeup) {
            if (!Thread.interrupted()) throw wakeup;
          }
        }
      } catch (IOException | RuntimeException failure) {
        lost(true);
      }

      // A non-last window's close can wait for foreground cleanup. Use this window's
      // writer so other windows can continue to receive input and control messages.
      VirtualTerminalService.CloseIntent intent;
      synchronized (this) {
        intent = pendingIntent;
      }
      if (intent == null || intent.result() != VirtualTerminalService.CloseResult.STOP_FOREGROUND) {
        return;
      }
      Thread.interrupted(); // Consume finish()'s wakeup before waiting for cleanup.
      long reply = 0L;
      try {
        host.completeNormalClose(intent);
      } catch (RuntimeException failure) {
        reply = -1L;
        host.frontendLost(attached.frontendId());
      }
      try {
        AwtermFrameCodec.writeFrame(
            sidecar.out, AwtermFrameCodec.CLOSE_TOKEN, sessionId, AwtermFrameCodec.encodeLong(reply));
      } catch (IOException ignored) {
        // Terminal cleanup already completed.
      }
    }
  }

  public AwtermFrontendProvider(
      FrontendHost host, Path hostJavaHome, Path awtermDir, PrintStream diagnostics) {
    this.host = Objects.requireNonNull(host, "host");
    this.hostJavaHome = Objects.requireNonNull(hostJavaHome, "hostJavaHome");
    this.awtermDir = Objects.requireNonNull(awtermDir, "awtermDir");
    this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics");
  }

  @Override
  public String id() {
    return "awterm";
  }

  @Override
  public boolean isAvailable() {
    return Files.isRegularFile(awtermJar()) && Files.isRegularFile(jvkApiJar());
  }

  public Path awtermJar() {
    return awtermDir.resolve("awterm.jar");
  }

  public Path jvkApiJar() {
    return awtermDir.resolve("api").resolve("jvk-api.jar");
  }

  /** Exposed for F4 verification of single-sidecar invariant (PID of the single sidecar JVM). */
  public long sidecarOsPid() {
    ActiveSidecar s = activeSidecar;
    return s != null && s.process != null && s.process.isAlive() ? s.process.pid() : -1L;
  }

  /**
   * Package-private test hook: attaches an already-running or custom-launched sidecar over a
   * freshly bound {@code 127.0.0.1:0} listener and 32-byte token handshake.
   */
  @FunctionalInterface
  interface SidecarLauncher {
    Process launch(int port, byte[] token) throws IOException;
  }

  @Override
  public long openWindow(String title, int cols, int rows) throws IOException {
    return openWindowWithLauncher(title, cols, rows, this::launchDefaultSidecar);
  }

  long openWindowWithLauncher(String title, int cols, int rows, SidecarLauncher launcher)
      throws IOException {
    if (cols <= 0 || rows <= 0) {
      throw new IllegalArgumentException("Terminal dimensions must be positive");
    }
    ActiveSidecar sidecar = ensureSidecar(launcher);
    long sid = nextSessionId.getAndIncrement();
    FrontendHost.AttachedTerminal attached = host.openTerminal(cols, rows);
    SessionBridge bridge = new SessionBridge(sid, sidecar, attached);
    sessions.put(sid, bridge);
    try {
      if (closed || sidecar.lostHandled.get()) throw new IOException("AWTerm sidecar closed");
      bridge.writer.start();
      AwtermFrameCodec.writeFrame(
          sidecar.out,
          AwtermFrameCodec.OPEN_WINDOW,
          sid,
          AwtermFrameCodec.encodeOpenWindow(cols, rows, title));
    } catch (IOException | RuntimeException writeFailure) {
      bridge.lost(false);
      throw writeFailure;
    }
    startOutputPump(sidecar, bridge);
    return sid;
  }

  @Override
  public int activeSessionCount() {
    return sessions.size();
  }

  private ActiveSidecar ensureSidecar(SidecarLauncher launcher) throws IOException {
    ActiveSidecar current = activeSidecar;
    if (current != null && !current.socket.isClosed() && !current.lostHandled.get()) {
      return current;
    }
    synchronized (sidecarLock) {
      if (closed) {
        throw new IOException("AwtermFrontendProvider is closed");
      }
      current = activeSidecar;
      if (current != null && !current.socket.isClosed() && !current.lostHandled.get()) {
        return current;
      }
      ActiveSidecar started = startAndHandshake(launcher);
      activeSidecar = started;
      Thread demux = new Thread(() -> demuxLoop(started), "awterm-sidecar-demux-" + started.generation);
      demux.setDaemon(true);
      demux.start();
      return started;
    }
  }

  private ActiveSidecar startAndHandshake(SidecarLauncher launcher) throws IOException {
    byte[] token = new byte[AwtermFrameCodec.TOKEN_BYTES];
    RANDOM.nextBytes(token);
    Process process = null;
    Socket accepted = null;
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      listener.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
      int port = listener.getLocalPort();
      process = launcher.launch(port, token.clone());
      accepted = listener.accept();
      accepted.setTcpNoDelay(true);
      accepted.setSoTimeout(HANDSHAKE_TIMEOUT_MS);

      long gen = nextConnectionGen.getAndIncrement();
      ActiveSidecar sidecar = new ActiveSidecar(gen, process, accepted);
      AwtermFrameCodec.Frame hello = AwtermFrameCodec.readFrame(sidecar.in);
      if (hello.type() != AwtermFrameCodec.HELLO
          || hello.sessionId() != 0L
          || hello.payload().length != 4 + AwtermFrameCodec.TOKEN_BYTES) {
        throw new IOException("Invalid HELLO frame from AWTerm sidecar");
      }
      int version = AwtermFrameCodec.getInt(hello.payload(), 0);
      byte[] receivedToken =
          Arrays.copyOfRange(hello.payload(), 4, 4 + AwtermFrameCodec.TOKEN_BYTES);
      boolean valid =
          version == AwtermFrameCodec.PROTOCOL_VERSION && MessageDigest.isEqual(token, receivedToken);
      Arrays.fill(token, (byte) 0); // Atomically consume one-time token.
      Arrays.fill(receivedToken, (byte) 0);
      if (!valid) {
        throw new IOException("AWTerm sidecar authentication failed");
      }
      AwtermFrameCodec.writeFrame(sidecar.out, AwtermFrameCodec.HELLO_OK, 0L, null);
      accepted.setSoTimeout(0);
      return sidecar;
    } catch (IOException | RuntimeException failure) {
      Arrays.fill(token, (byte) 0);
      if (accepted != null) {
        try {
          accepted.close();
        } catch (IOException ignored) {
        }
      }
      if (process != null) {
        process.destroyForcibly();
      }
      if (failure instanceof IOException io) throw io;
      throw new IOException("Failed to start AWTerm sidecar: " + failure.getMessage(), failure);
    }
  }

  private Process launchDefaultSidecar(int port, byte[] token) throws IOException {
    if (!isAvailable()) {
      throw new IOException(
          "AWTerm distribution unavailable at " + awtermDir + " (expected awterm.jar and api/jvk-api.jar)");
    }
    Path javaBin = resolveHostJavaExecutable(hostJavaHome);
    String cp =
        awtermJar().toAbsolutePath().normalize()
            + File.pathSeparator
            + jvkApiJar().toAbsolutePath().normalize();
    List<String> command =
        List.of(
            javaBin.toString(),
            "-cp",
            cp,
            "org.awterm.AWTerm",
            "--host",
            "--port",
            Integer.toString(port));
    ProcessBuilder pb = new ProcessBuilder(command);
    pb.redirectError(ProcessBuilder.Redirect.INHERIT);
    pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
    Process process = pb.start();
    try (OutputStream stdin = process.getOutputStream()) {
      stdin.write(token);
      stdin.flush();
    }
    return process;
  }

  static Path resolveHostJavaExecutable(Path javaHome) throws IOException {
    Path unix = javaHome.resolve("bin").resolve("java");
    if (Files.isRegularFile(unix)) return unix.toAbsolutePath().normalize();
    Path win = javaHome.resolve("bin").resolve("java.exe");
    if (Files.isRegularFile(win)) return win.toAbsolutePath().normalize();
    throw new IOException("Cannot locate java launcher under host java.home: " + javaHome);
  }

  private void startOutputPump(ActiveSidecar sidecar, SessionBridge bridge) {
    Thread pump =
        new Thread(
            () -> {
              byte[] buf = new byte[PTY_READ_CHUNK];
              try {
                while (!bridge.finished) {
                  int n = bridge.attached.io().output().read(buf);
                  if (n < 0) break;
                  if (n == 0) continue;
                  byte[] slice = Arrays.copyOf(buf, n);
                  AwtermFrameCodec.writeFrame(
                      sidecar.out, AwtermFrameCodec.PTY_OUT, bridge.sessionId, slice);
                }
              } catch (IOException failure) {
                bridge.lost(true);
              } finally {
                if (bridge.finish()) bridge.sendClose();
              }
            },
            "awterm-pty-out-" + bridge.sessionId);
    pump.setDaemon(true);
    pump.start();
  }

  private void demuxLoop(ActiveSidecar sidecar) {
    try {
      while (!closed && !sidecar.lostHandled.get()) {
        AwtermFrameCodec.Frame frame = AwtermFrameCodec.readFrame(sidecar.in);
        handleSidecarFrame(sidecar, frame);
      }
    } catch (EOFException eof) {
      // Sidecar exited or closed connection.
    } catch (IOException failure) {
      if (!closed) {
        diagnostics.println("AWTERM_SIDECAR_DISCONNECTED: " + failure.getMessage());
      }
    } finally {
      handleConnectionLost(sidecar);
    }
  }

  private void handleSidecarFrame(ActiveSidecar sidecar, AwtermFrameCodec.Frame frame) {
    long sid = frame.sessionId();
    SessionBridge bridge = sessions.get(sid);
    if (bridge == null || bridge.sidecar != sidecar || bridge.finished) {
      return; // Reject stale or unknown session IDs.
    }
    try {
      switch (frame.type()) {
        case AwtermFrameCodec.PTY_IN -> {
          if (frame.payload().length > 0 && !bridge.input.offer(frame.payload())) {
            // A full queue is a transport failure for this window only. Never drop
            // individual bytes or wait for a blocked VT on the shared reader.
            diagnostics.println("AWTERM_INPUT_OVERFLOW: session " + sid);
            bridge.lost(true);
          }
        }
        case AwtermFrameCodec.INTERRUPT -> bridge.interruptInput();
        case AwtermFrameCodec.RESIZE -> {
          if (frame.payload().length == 8) {
            int cols = AwtermFrameCodec.getInt(frame.payload(), 0);
            int rows = AwtermFrameCodec.getInt(frame.payload(), 4);
            if (cols > 0 && rows > 0) {
              bridge.attached.io().resize(cols, rows);
            }
          }
        }
        case AwtermFrameCodec.REQUEST_CLOSE -> {
          long replyToken;
          synchronized (bridge) {
            if (bridge.finished) {
              replyToken = 0L;
            } else {
              var intent = host.requestClose(bridge.attached.frontendId());
              bridge.pendingIntent = intent;
              if (intent.result() == VirtualTerminalService.CloseResult.STOP_FOREGROUND) {
                bridge.finish();
                return; // The writer returns CLOSE_TOKEN after completing the close.
              }
              replyToken = intent.token();
            }
          }
          AwtermFrameCodec.writeFrame(
              sidecar.out,
              AwtermFrameCodec.CLOSE_TOKEN,
              sid,
              AwtermFrameCodec.encodeLong(replyToken));
        }
        case AwtermFrameCodec.DECIDE_CLOSE -> {
          if (frame.payload().length != 9) {
            AwtermFrameCodec.writeFrame(
                sidecar.out,
                AwtermFrameCodec.DECIDE_ACK,
                sid,
                AwtermFrameCodec.encodeDecideAck(false, "Malformed DECIDE_CLOSE"));
            return;
          }
          long token = AwtermFrameCodec.getLong(frame.payload(), 0);
          boolean shutdown = frame.payload()[8] != 0;
          boolean ok = false;
          String errMsg = "";
          synchronized (bridge) {
            var intent = bridge.pendingIntent;
            if (intent == null || intent.token() != token) {
              errMsg = "Stale close token";
            } else {
              bridge.pendingIntent = null;
              if (shutdown) bridge.finish();
              host.decideClose(intent, shutdown);
              ok = true;
            }
          }
          AwtermFrameCodec.writeFrame(
              sidecar.out,
              AwtermFrameCodec.DECIDE_ACK,
              sid,
              AwtermFrameCodec.encodeDecideAck(ok, errMsg));
        }
        case AwtermFrameCodec.CLOSE_SESSION -> bridge.lost(false);
        default -> {
          // Ignore unknown frame types safely.
        }
      }
    } catch (RuntimeException | IOException failure) {
      if (frame.type() == AwtermFrameCodec.REQUEST_CLOSE) {
        try {
          AwtermFrameCodec.writeFrame(
              sidecar.out, AwtermFrameCodec.CLOSE_TOKEN, sid, AwtermFrameCodec.encodeLong(-1L));
        } catch (IOException ignored) {
        }
      } else if (frame.type() == AwtermFrameCodec.DECIDE_CLOSE) {
        try {
          AwtermFrameCodec.writeFrame(
              sidecar.out,
              AwtermFrameCodec.DECIDE_ACK,
              sid,
              AwtermFrameCodec.encodeDecideAck(false, failure.getMessage()));
        } catch (IOException ignored) {
        }
      }
    }
  }

  private void handleConnectionLost(ActiveSidecar sidecar) {
    if (!sidecar.lostHandled.compareAndSet(false, true)) return;
    synchronized (sidecarLock) {
      if (activeSidecar == sidecar) {
        activeSidecar = null;
      }
    }
    try {
      sidecar.socket.close();
    } catch (IOException ignored) {
    }
    List<SessionBridge> affected = new ArrayList<>();
    for (var entry : sessions.entrySet()) {
      if (entry.getValue().sidecar == sidecar) {
        if (sessions.remove(entry.getKey(), entry.getValue())) {
          affected.add(entry.getValue());
        }
      }
    }
    for (SessionBridge bridge : affected) {
      bridge.lost(false);
    }
  }

  @Override
  public void close() {
    closed = true;
    ActiveSidecar sidecar;
    synchronized (sidecarLock) {
      sidecar = activeSidecar;
      activeSidecar = null;
    }
    if (sidecar != null) {
      handleConnectionLost(sidecar);
      Process p = sidecar.process;
      if (p != null && p.isAlive()) {
        try {
          if (!p.waitFor(3, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            p.waitFor(2, TimeUnit.SECONDS);
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          p.destroyForcibly();
        }
      }
    }
  }
}

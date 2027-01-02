package org.espressh.runtime.frontend;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.espressh.core.VirtualTerminalService;

/**
 * Pure-JDK local web terminal frontend provider ({@code xterm}) over {@code 127.0.0.1:0}.
 *
 * <p>Security and lifecycle invariants:
 *
 * <ul>
 *   <li>Binds strictly to {@code 127.0.0.1:0}. Launch URL never carries credentials.
 *   <li>Generates a short-lived one-time pairing code displayed only on the interactive Host
 *       Console; refuses pairing if no interactive console is present.
 *   <li>Validates exact {@code Host: 127.0.0.1:<port>} on all HTTP requests and exact {@code
 *       Origin: http://127.0.0.1:<port>} on state-changing POSTs and WebSocket handshakes.
 *   <li>Issues single-use WebSocket tickets via authenticated {@code POST /api/ws-ticket}; verifies
 *       the ticket in the first WebSocket message before allocating any VT.
 *   <li>The Host delegates URLs to the desktop browser. The browser owns its process lifetime.
 * </ul>
 */
public final class XtermFrontendProvider implements FrontendProvider {
  private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
  private static final int MAX_HTTP_HEADER_BYTES = 16_384;
  private static final int MAX_HTTP_BODY_BYTES = 16_384;
  private static final int MAX_WS_PAYLOAD_BYTES = 65_536;
  private static final int PTY_READ_CHUNK = 16_384;
  private static final int DEFAULT_MAX_PAIR_ATTEMPTS = 5;
  private static final int MAX_PAIRING_CODES = 64;
  private static final long DEFAULT_PAIR_TTL_MS = 120_000L;
  private static final long DEFAULT_TICKET_TTL_MS = 30_000L;
  private static final int WS_AUTH_TIMEOUT_MS = 5_000;
  private static final String PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private final FrontendHost host;
  private final PrintStream consoleOut;
  private final boolean interactiveConsole;
  private final Path trustedBrowserPath;
  private final long pairTtlMs;
  private final long ticketTtlMs;
  private final int maxPairAttempts;
  private final LongSupplier nowMillis;

  private final Object serverLock = new Object();
  private final Object authLock = new Object();
  private final AtomicLong nextSessionId = new AtomicLong(1L);
  private final ConcurrentHashMap<String, Long> httpSessions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicInteger> sessionCredits = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, TicketRecord> wsTickets = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, WsSession> activeWsSessions = new ConcurrentHashMap<>();

  private volatile boolean closed;
  private volatile ServerSocket serverSocket;
  private volatile int boundPort = -1;

  // Protected by authLock. Keep spent codes until expiry or capacity pressure so
  // a duplicate POST cannot use up a different window's remaining attempts.
  private final ArrayList<PairingCode> pairingCodes = new ArrayList<>();

  private static final class PairingCode {
    final byte[] value;
    final long expiresAt;
    int attemptsLeft;

    PairingCode(byte[] value, long expiresAt, int attemptsLeft) {
      this.value = value;
      this.expiresAt = expiresAt;
      this.attemptsLeft = attemptsLeft;
    }
  }

  private record TicketRecord(String sessionToken, long expiresAtMs) {}

  private static final class WsSession {
    final long id;
    final String sessionToken;
    final Socket socket;
    final OutputStream out;
    final FrontendHost.AttachedTerminal attached;
    final AtomicBoolean finished = new AtomicBoolean();
    volatile VirtualTerminalService.CloseIntent pendingIntent;

    WsSession(
        long id,
        String sessionToken,
        Socket socket,
        OutputStream out,
        FrontendHost.AttachedTerminal attached) {
      this.id = id;
      this.sessionToken = sessionToken;
      this.socket = socket;
      this.out = out;
      this.attached = attached;
    }
  }

  public XtermFrontendProvider(
      FrontendHost host,
      PrintStream consoleOut,
      boolean interactiveConsole,
      Path trustedBrowserPath) {
    this(
        host,
        consoleOut,
        interactiveConsole,
        trustedBrowserPath,
        DEFAULT_PAIR_TTL_MS,
        DEFAULT_TICKET_TTL_MS,
        DEFAULT_MAX_PAIR_ATTEMPTS);
  }

  XtermFrontendProvider(
      FrontendHost host,
      PrintStream consoleOut,
      boolean interactiveConsole,
      Path trustedBrowserPath,
      long pairTtlMs,
      long ticketTtlMs,
      int maxPairAttempts) {
    this(host, consoleOut, interactiveConsole, trustedBrowserPath, pairTtlMs, ticketTtlMs,
        maxPairAttempts, System::currentTimeMillis);
  }

  XtermFrontendProvider(
      FrontendHost host,
      PrintStream consoleOut,
      boolean interactiveConsole,
      Path trustedBrowserPath,
      long pairTtlMs,
      long ticketTtlMs,
      int maxPairAttempts,
      LongSupplier nowMillis) {
    this.host = Objects.requireNonNull(host, "host");
    this.consoleOut = Objects.requireNonNull(consoleOut, "consoleOut");
    this.interactiveConsole = interactiveConsole;
    this.trustedBrowserPath = trustedBrowserPath;
    this.pairTtlMs = pairTtlMs;
    this.ticketTtlMs = ticketTtlMs;
    this.maxPairAttempts = maxPairAttempts;
    this.nowMillis = nowMillis;
  }

  @Override
  public String id() {
    return "xterm";
  }

  @Override
  public boolean isAvailable() {
    return interactiveConsole;
  }

  public int boundPort() {
    return boundPort;
  }

  public String baseUrl() {
    int port = boundPort;
    if (port <= 0) {
      throw new IllegalStateException("XtermFrontendProvider server is not started");
    }
    return "http://127.0.0.1:" + port + "/";
  }

  @Override
  public synchronized long openWindow(String title, int cols, int rows) throws IOException {
    if (!interactiveConsole) {
      throw new IOException(
          "Interactive Host Console is required to display one-time xterm pairing code");
    }
    ensureServerStarted();
    String url = baseUrl();
    if (trustedBrowserPath != null) {
      WsSession target = activeWsSessions.values().stream()
          .filter(session -> !session.finished.get() && httpSessions.containsKey(session.sessionToken))
          .findFirst().orElse(null);
      if (target != null) {
        AtomicInteger credits = sessionCredits.get(target.sessionToken);
        if (credits != null && grantCredit(credits)) {
          try {
            sendWsText(target.out, "{\"type\":\"new_tab\",\"auto\":true}");
            consoleOut.println("XTERM_TAB_OPENED: " + url);
            consoleOut.flush();
            return 0L;
          } catch (IOException staleSocket) {
            credits.decrementAndGet();
          }
        }
      }
    }
    String code = issueNewPairingCode();
    try {
      if (trustedBrowserPath != null && nowMillis.getAsLong() >= awaitingBrowserUntil) {
        launchBrowser(url);
        awaitingBrowserUntil = nowMillis.getAsLong() + pairTtlMs;
      }
    } catch (IOException failure) {
      synchronized (authLock) {
        pairingCodes.remove(findPairingCode(code.getBytes(StandardCharsets.US_ASCII)));
      }
      throw failure;
    }
    consoleOut.println("XTERM_URL: " + url);
    consoleOut.println("XTERM_PAIRING_CODE: " + code + " (valid once, expires in " + (pairTtlMs / 1000) + "s)");
    consoleOut.flush();
    return 0L;
  }

  private static boolean grantCredit(AtomicInteger credits) {
    while (true) {
      int cur = credits.get();
      if (cur >= MAX_PAIRING_CODES) return false;
      if (credits.compareAndSet(cur, cur + 1)) return true;
    }
  }

  private static boolean consumeCredit(AtomicInteger credits) {
    while (true) {
      int cur = credits.get();
      if (cur <= 0) return false;
      if (credits.compareAndSet(cur, cur - 1)) return true;
    }
  }

  @Override
  public int activeSessionCount() {
    return activeWsSessions.size();
  }

  void ensureServerStarted() throws IOException {
    if (serverSocket != null && !serverSocket.isClosed()) {
      return;
    }
    synchronized (serverLock) {
      if (closed) {
        throw new IOException("XtermFrontendProvider is closed");
      }
      if (serverSocket != null && !serverSocket.isClosed()) {
        return;
      }
      ServerSocket ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
      serverSocket = ss;
      boundPort = ss.getLocalPort();
      Thread acceptThread = new Thread(() -> acceptLoop(ss), "xterm-http-accept-" + boundPort);
      acceptThread.setDaemon(true);
      acceptThread.start();
    }
  }

  private String issueNewPairingCode() throws IOException {
    synchronized (authLock) {
      if (closed) throw new IOException("XtermFrontendProvider is closed");
      long now = nowMillis.getAsLong();
      pairingCodes.removeIf(code -> now >= code.expiresAt);
      if (pairingCodes.size() >= MAX_PAIRING_CODES) {
        pairingCodes.removeIf(code -> code.attemptsLeft == 0);
        if (pairingCodes.size() >= MAX_PAIRING_CODES) {
          throw new IOException("Too many pending xterm windows. Pair a window or wait for expiry.");
        }
      }
      byte[] value = new byte[8];
      do {
        for (int i = 0; i < value.length; i++) {
          value[i] = (byte) PAIR_ALPHABET.charAt(RANDOM.nextInt(PAIR_ALPHABET.length()));
        }
      } while (findPairingCode(value) != null);
      pairingCodes.add(new PairingCode(value, now + pairTtlMs, maxPairAttempts));
      return new String(value, StandardCharsets.US_ASCII);
    }
  }

  private PairingCode findPairingCode(byte[] value) {
    PairingCode match = null;
    for (PairingCode code : pairingCodes) {
      if (MessageDigest.isEqual(code.value, value)) match = code;
    }
    return match;
  }

  private String exchangePairingCode(String submitted) {
    byte[] value = submitted.trim().toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
    synchronized (authLock) {
      if (closed) return null;
      long now = nowMillis.getAsLong();
      PairingCode match = findPairingCode(value);
      if (match == null) {
        // A guess without a window ID is tried against every pending code.
        for (PairingCode code : pairingCodes) {
          if (code.attemptsLeft > 0 && now < code.expiresAt) code.attemptsLeft--;
        }
        return null;
      }
      if (match.attemptsLeft <= 0 || now >= match.expiresAt) return null;
      match.attemptsLeft = 0;
      byte[] rawSid = new byte[32];
      RANDOM.nextBytes(rawSid);
      String sid = HEX.formatHex(rawSid);
      httpSessions.put(sid, now);
      sessionCredits.put(sid, new AtomicInteger(1));
      return sid;
    }
  }

  private long awaitingBrowserUntil;
  private static final Path GIO = Path.of("/usr/bin/gio");
  private static final Path MAC_OPEN = Path.of("/usr/bin/open");

  public static Path desktopBrowser() {
    return System.getProperty("os.name").startsWith("Mac") ? MAC_OPEN : GIO;
  }

  private void launchBrowser(String url) throws IOException {
    if (!trustedBrowserPath.isAbsolute() || !Files.isRegularFile(trustedBrowserPath)
        || !Files.isExecutable(trustedBrowserPath)) {
      throw new IOException("Browser launcher unavailable: " + trustedBrowserPath);
    }
    boolean desktop = trustedBrowserPath.equals(desktopBrowser());
    ProcessBuilder command;
    if (desktop && trustedBrowserPath.equals(GIO)) {
      if (System.getenv("DISPLAY") == null && System.getenv("WAYLAND_DISPLAY") == null) {
        throw new IOException("No graphical desktop for the default browser");
      }
      command = new ProcessBuilder(GIO.toString(), "open", url);
    } else if (desktop) {
      command = new ProcessBuilder(MAC_OPEN.toString(), url);
    } else {
      command = new ProcessBuilder(trustedBrowserPath.toString(), "--app=" + url);
    }
    Process launcher = command.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      // Desktop launchers acknowledge the request. A directly configured browser may stay alive.
      if (launcher.waitFor(desktop ? 5000 : 250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        if (launcher.exitValue() != 0) throw new IOException("Browser launch failed (exit " + launcher.exitValue() + ")");
      } else if (desktop) {
        launcher.destroy();
        throw new IOException("Default browser launcher timed out");
      }
    } catch (InterruptedException interrupted) {
      if (desktop) launcher.destroy();
      Thread.currentThread().interrupt();
      throw new IOException("Browser launch interrupted", interrupted);
    }
  }

  private void acceptLoop(ServerSocket ss) {
    AtomicInteger workerSeq = new AtomicInteger(1);
    while (!closed && !ss.isClosed()) {
      try {
        Socket client = ss.accept();
        client.setTcpNoDelay(true);
        Thread worker =
            new Thread(
                () -> handleConnection(client),
                "xterm-conn-" + boundPort + "-" + workerSeq.getAndIncrement());
        worker.setDaemon(true);
        worker.start();
      } catch (IOException ignored) {
        if (closed || ss.isClosed()) break;
      }
    }
  }

  private void handleConnection(Socket socket) {
    boolean upgradedToWs = false;
    try {
      socket.setSoTimeout(10_000);
      InputStream rawIn = new BufferedInputStream(socket.getInputStream());
      OutputStream rawOut = new BufferedOutputStream(socket.getOutputStream());
      HttpRequest req = readHttpRequest(rawIn);
      if (req == null) return;

      String expectedHost = "127.0.0.1:" + boundPort;
      String expectedOrigin = "http://" + expectedHost;
      String hostHeader = req.headers.get("host");
      if (!expectedHost.equals(hostHeader)) {
        writeHttpResponse(rawOut, 403, "Forbidden", "text/plain", "Invalid Host header", null);
        return;
      }

      String path = req.path;
      String query = req.query;
      if ("GET".equals(req.method) && serveAsset(rawOut, path)) {
        return;
      }

      if ("POST".equals(req.method) && "/api/pair".equals(path)) {
        if (!expectedOrigin.equals(req.headers.get("origin"))) {
          writeHttpResponse(rawOut, 403, "Forbidden", "application/json", "{\"error\":\"Invalid Origin\"}", null);
          return;
        }
        handlePair(req, rawOut);
        return;
      }

      if ("POST".equals(req.method) && "/api/ws-ticket".equals(path)) {
        if (!expectedOrigin.equals(req.headers.get("origin"))) {
          writeHttpResponse(rawOut, 403, "Forbidden", "application/json", "{\"error\":\"Invalid Origin\"}", null);
          return;
        }
        handleWsTicket(req, rawOut);
        return;
      }

      if ("GET".equals(req.method) && "/ws".equals(path)) {
        if (!expectedOrigin.equals(req.headers.get("origin"))) {
          writeHttpResponse(rawOut, 403, "Forbidden", "text/plain", "Invalid Origin", null);
          return;
        }
        if (query != null && !query.isEmpty()) {
          // Never accept credentials or tickets in URL query string.
          writeHttpResponse(rawOut, 400, "Bad Request", "text/plain", "Query parameters are not allowed on /ws", null);
          return;
        }
        String upgrade = req.headers.getOrDefault("upgrade", "");
        String wsKey = req.headers.get("sec-websocket-key");
        if (!"websocket".equalsIgnoreCase(upgrade) || wsKey == null || wsKey.isBlank()) {
          writeHttpResponse(rawOut, 400, "Bad Request", "text/plain", "Expected WebSocket upgrade", null);
          return;
        }
        upgradedToWs = true;
        handleWebSocket(socket, rawIn, rawOut, wsKey.trim());
        return;
      }

      writeHttpResponse(rawOut, 404, "Not Found", "text/plain", "Not Found", null);
    } catch (IOException ignored) {
      // Client disconnected or malformed request.
    } finally {
      if (!upgradedToWs) {
        try {
          socket.close();
        } catch (IOException ignored) {
        }
      }
    }
  }

  private void handlePair(HttpRequest req, OutputStream out) throws IOException {
    if (!interactiveConsole) {
      writeHttpResponse(
          out,
          403,
          "Forbidden",
          "application/json",
          "{\"error\":\"Pairing requires interactive Host Console\"}",
          null);
      return;
    }
    String submitted = extractJsonString(req.body, "code");
    if (submitted == null || submitted.isBlank()) {
      writeHttpResponse(
          out, 400, "Bad Request", "application/json", "{\"error\":\"Missing code\"}", null);
      return;
    }
    String sid = exchangePairingCode(submitted);
    if (sid == null) {
      writeHttpResponse(
          out,
          401,
          "Unauthorized",
          "application/json",
          "{\"error\":\"Invalid, expired, or consumed pairing code\"}",
          null);
      return;
    }
    String cookie = "espressh_sid=" + sid + "; HttpOnly; SameSite=Strict; Path=/";
    writeHttpResponse(
        out, 200, "OK", "application/json", "{\"ok\":true}", Map.of("Set-Cookie", cookie));
  }

  private void handleWsTicket(HttpRequest req, OutputStream out) throws IOException {
    String sid = extractCookie(req.headers.get("cookie"), "espressh_sid");
    if (sid == null || !httpSessions.containsKey(sid)) {
      writeHttpResponse(
          out, 401, "Unauthorized", "application/json", "{\"error\":\"Authentication required\"}", null);
      return;
    }
    AtomicInteger credits = sessionCredits.get(sid);
    if (credits == null || !consumeCredit(credits)) {
      writeHttpResponse(
          out,
          403,
          "Forbidden",
          "application/json",
          "{\"error\":\"No authorized terminal window pending\"}",
          null);
      return;
    }
    byte[] rawTicket = new byte[32];
    RANDOM.nextBytes(rawTicket);
    String ticket = HEX.formatHex(rawTicket);
    wsTickets.put(ticket, new TicketRecord(sid, nowMillis.getAsLong() + ticketTtlMs));
    writeHttpResponse(
        out, 200, "OK", "application/json", "{\"ticket\":\"" + ticket + "\"}", null);
  }

  private void handleWebSocket(Socket socket, InputStream in, OutputStream out, String wsKey) {
    WsSession session = null;
    try {
      String accept = computeWsAccept(wsKey);
      String handshake =
          "HTTP/1.1 101 Switching Protocols\r\n"
              + "Upgrade: websocket\r\n"
              + "Connection: Upgrade\r\n"
              + "Sec-WebSocket-Accept: "
              + accept
              + "\r\n\r\n";
      out.write(handshake.getBytes(StandardCharsets.US_ASCII));
      out.flush();

      // Step 1: Must authenticate via first text frame BEFORE allocating any VT.
      socket.setSoTimeout(WS_AUTH_TIMEOUT_MS);
      WsFrame first = readWsFrame(in);
      if (first == null || first.opcode != 0x1) {
        sendWsClose(out, 1008, "Auth required");
        return;
      }
      String authJson = new String(first.payload, StandardCharsets.UTF_8);
      String type = extractJsonString(authJson, "type");
      String ticket = extractJsonString(authJson, "ticket");
      int cols = clampDim(extractJsonInt(authJson, "cols", 80), 80);
      int rows = clampDim(extractJsonInt(authJson, "rows", 24), 24);
      if (!"auth".equals(type) || ticket == null || ticket.isBlank()) {
        sendWsText(out, "{\"type\":\"error\",\"message\":\"Unauthorized\"}");
        sendWsClose(out, 1008, "Unauthorized");
        return;
      }
      TicketRecord record = wsTickets.remove(ticket); // Atomic single-use consumption.
      if (record == null
          || nowMillis.getAsLong() >= record.expiresAtMs()
          || !httpSessions.containsKey(record.sessionToken())) {
        sendWsText(out, "{\"type\":\"error\",\"message\":\"Invalid or expired ticket\"}");
        sendWsClose(out, 1008, "Unauthorized");
        return;
      }

      // Step 2: Ticket verified; now allocate VT and start pumping.
      socket.setSoTimeout(0);
      long sid = nextSessionId.getAndIncrement();
      FrontendHost.AttachedTerminal attached = host.openTerminal(cols, rows);
      session = new WsSession(sid, record.sessionToken(), socket, out, attached);
      synchronized (this) {
        if (closed) return;
        boolean firstPage = awaitingBrowserUntil != 0;
        awaitingBrowserUntil = 0;
        activeWsSessions.put(sid, session);
        sendWsText(out, "{\"type\":\"ready\",\"sessionId\":" + sid + "}");
        if (firstPage && trustedBrowserPath != null) {
          int pending = 0;
          synchronized (authLock) {
            long now = nowMillis.getAsLong();
            for (PairingCode code : pairingCodes) {
              if (code.expiresAt > now && code.attemptsLeft > 0) {
                code.attemptsLeft = 0;
                pending++;
              }
            }
          }
          AtomicInteger credits = sessionCredits.get(record.sessionToken());
          for (int i = 0; i < pending; i++) {
            if (credits != null && grantCredit(credits)) {
              sendWsText(out, "{\"type\":\"new_tab\",\"auto\":true}");
            }
          }
        }
      }
      startWsOutputPump(session);

      while (!closed && !session.finished.get()) {
        WsFrame frame = readWsFrame(in);
        if (frame == null) break;
        if (frame.opcode == 0x8) {
          // Close frame
          break;
        } else if (frame.opcode == 0x9) {
          // Ping -> Pong
          sendWsControl(out, 0xA, frame.payload);
        } else if (frame.opcode == 0x1) {
          handleClientMessage(session, new String(frame.payload, StandardCharsets.UTF_8));
        }
      }
    } catch (IOException ignored) {
      // Connection closed or failed.
    } finally {
      if (session != null) {
        synchronized (this) {
          activeWsSessions.remove(session.id, session);
          if (trustedBrowserPath != null && activeWsSessions.isEmpty()) {
            httpSessions.remove(session.sessionToken);
            sessionCredits.remove(session.sessionToken);
          }
        }
        if (session.finished.compareAndSet(false, true)) {
          host.frontendLost(session.attached.frontendId());
        }
      }
      try {
        socket.close();
      } catch (IOException ignored) {
      }
    }
  }

  private void startWsOutputPump(WsSession session) {
    Thread pump =
        new Thread(
            () -> {
              byte[] buf = new byte[PTY_READ_CHUNK];
              try {
                while (!session.finished.get() && !closed) {
                  int n = session.attached.io().output().read(buf);
                  if (n < 0) break;
                  if (n == 0) continue;
                  String b64 = Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(buf, n));
                  sendWsText(session.out, "{\"type\":\"output_b64\",\"data\":\"" + b64 + "\"}");
                }
              } catch (IOException ignored) {
              } finally {
                if (session.finished.compareAndSet(false, true)) {
                  activeWsSessions.remove(session.id, session);
                  try {
                    sendWsText(session.out, "{\"type\":\"closed\"}");
                    sendWsClose(session.out, 1000, "Terminal closed");
                  } catch (IOException ignored) {
                  }
                  try {
                    session.socket.close();
                  } catch (IOException ignored) {
                  }
                }
              }
            },
            "xterm-pty-out-" + session.id);
    pump.setDaemon(true);
    pump.start();
  }

  private void handleClientMessage(WsSession session, String json) throws IOException {
    String type = extractJsonString(json, "type");
    if (type == null) return;
    switch (type) {
      case "input" -> {
        String data = extractJsonString(json, "data");
        if (data != null && !data.isEmpty()) {
          session.attached.io().input().write(data.getBytes(StandardCharsets.UTF_8));
          session.attached.io().input().flush();
        }
      }
      case "input_b64" -> {
        String b64 = extractJsonString(json, "data");
        if (b64 != null && !b64.isEmpty()) {
          session.attached.io().input().write(Base64.getDecoder().decode(b64));
          session.attached.io().input().flush();
        }
      }
      case "interrupt" -> session.attached.io().interrupt();
      case "resize" -> {
        int cols = extractJsonInt(json, "cols", -1);
        int rows = extractJsonInt(json, "rows", -1);
        if (cols > 0 && rows > 0) {
          session.attached.io().resize(cols, rows);
        }
      }
      case "request_close" -> {
        long token;
        synchronized (session) {
          if (session.finished.get()) {
            token = 0L;
          } else {
            var intent = host.requestClose(session.attached.frontendId());
            if (intent.result() == VirtualTerminalService.CloseResult.STOP_FOREGROUND) {
              session.finished.set(true);
              activeWsSessions.remove(session.id, session);
              host.completeNormalClose(intent);
              token = 0L;
            } else {
              session.pendingIntent = intent;
              token = intent.token();
            }
          }
        }
        sendWsText(session.out, "{\"type\":\"close_token\",\"token\":" + token + "}");
      }
      case "decide_close" -> {
        long token = extractJsonLong(json, "token", -1L);
        boolean shutdown = extractJsonBoolean(json, "shutdown", false);
        boolean ok = false;
        synchronized (session) {
          var intent = session.pendingIntent;
          if (intent != null && intent.token() == token) {
            session.pendingIntent = null;
            if (shutdown) {
              session.finished.set(true);
              activeWsSessions.remove(session.id, session);
            }
            host.decideClose(intent, shutdown);
            ok = true;
          }
        }
        sendWsText(session.out, "{\"type\":\"decide_ack\",\"ok\":" + ok + "}");
      }
      default -> {
        // Ignore unknown message types safely.
      }
    }
  }

  @Override
  public void close() {
    closed = true;
    ServerSocket ss;
    synchronized (serverLock) {
      ss = serverSocket;
      serverSocket = null;
    }
    if (ss != null) {
      try {
        ss.close();
      } catch (IOException ignored) {
      }
    }
    for (WsSession session : activeWsSessions.values()) {
      activeWsSessions.remove(session.id, session);
      try {
        session.socket.close();
      } catch (IOException ignored) {
      }
      if (session.finished.compareAndSet(false, true)) {
        host.frontendLost(session.attached.frontendId());
      }
    }
    synchronized (authLock) {
      pairingCodes.clear();
      httpSessions.clear();
      sessionCredits.clear();
    }
    wsTickets.clear();
    // Never kill shared browser processes.
  }

  // ---- Minimal RFC 6455 & HTTP/1.1 helpers (pure JDK) ----

  private record HttpRequest(
      String method, String path, String query, Map<String, String> headers, String body) {}

  private record WsFrame(int opcode, byte[] payload) {}

  private static HttpRequest readHttpRequest(InputStream in) throws IOException {
    ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
    int state = 0;
    while (headerBuf.size() < MAX_HTTP_HEADER_BYTES) {
      int b = in.read();
      if (b < 0) return null;
      headerBuf.write(b);
      if (state == 0 && b == '\r') state = 1;
      else if (state == 1 && b == '\n') state = 2;
      else if (state == 2 && b == '\r') state = 3;
      else if (state == 3 && b == '\n') break;
      else state = (b == '\r') ? 1 : 0;
    }
    if (state != 3) throw new IOException("HTTP headers too large or malformed");
    String raw = headerBuf.toString(StandardCharsets.ISO_8859_1);
    String[] lines = raw.split("\r\n");
    if (lines.length == 0) return null;
    String[] requestLine = lines[0].split(" ");
    if (requestLine.length < 2) return null;
    String method = requestLine[0];
    String target = requestLine[1];
    String path = target;
    String query = null;
    int q = target.indexOf('?');
    if (q >= 0) {
      path = target.substring(0, q);
      query = target.substring(q + 1);
    }
    Map<String, String> headers = new HashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0) {
        headers.put(
            lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
            lines[i].substring(colon + 1).trim());
      }
    }
    int contentLength = 0;
    String cl = headers.get("content-length");
    if (cl != null) {
      try {
        contentLength = Integer.parseInt(cl);
      } catch (NumberFormatException bad) {
        throw new IOException("Invalid Content-Length");
      }
      if (contentLength < 0 || contentLength > MAX_HTTP_BODY_BYTES) {
        throw new IOException("HTTP body exceeds limit");
      }
    }
    String body = "";
    if (contentLength > 0) {
      byte[] bodyBytes = new byte[contentLength];
      new DataInputStream(in).readFully(bodyBytes);
      body = new String(bodyBytes, StandardCharsets.UTF_8);
    }
    return new HttpRequest(method, path, query, headers, body);
  }

  private static void writeHttpResponse(
      OutputStream out,
      int status,
      String reason,
      String contentType,
      String body,
      Map<String, String> extraHeaders)
      throws IOException {
    writeResponseBytes(out, status, reason, contentType, body.getBytes(StandardCharsets.UTF_8), extraHeaders);
  }

  private static void writeResponseBytes(
      OutputStream out, int status, String reason, String contentType, byte[] bytes,
      Map<String, String> extraHeaders) throws IOException {
    StringBuilder sb = new StringBuilder();
    sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
    sb.append("Content-Type: ").append(contentType).append("\r\n");
    sb.append("Content-Length: ").append(bytes.length).append("\r\n");
    sb.append("Cache-Control: no-store\r\n");
    sb.append("Connection: close\r\n");
    if (extraHeaders != null) {
      for (var e : extraHeaders.entrySet()) {
        sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
      }
    }
    sb.append("\r\n");
    out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    out.write(bytes);
    out.flush();
  }

  private static String computeWsAccept(String key) {
    try {
      MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
      byte[] digest = sha1.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
      return Base64.getEncoder().encodeToString(digest);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static WsFrame readWsFrame(InputStream in) throws IOException {
    int b0 = in.read();
    if (b0 < 0) return null;
    int b1 = in.read();
    if (b1 < 0) throw new EOFException();
    int opcode = b0 & 0x0F;
    boolean masked = (b1 & 0x80) != 0;
    long len = b1 & 0x7F;
    DataInputStream dis = new DataInputStream(in);
    if (len == 126) {
      len = dis.readUnsignedShort();
    } else if (len == 127) {
      len = dis.readLong();
    }
    if (len < 0 || len > MAX_WS_PAYLOAD_BYTES) {
      throw new IOException("WebSocket frame exceeds limit: " + len);
    }
    byte[] mask = null;
    if (masked) {
      mask = new byte[4];
      dis.readFully(mask);
    }
    byte[] payload = new byte[(int) len];
    if (len > 0) {
      dis.readFully(payload);
      if (masked) {
        for (int i = 0; i < payload.length; i++) {
          payload[i] ^= mask[i & 3];
        }
      }
    }
    return new WsFrame(opcode, payload);
  }

  private static void sendWsText(OutputStream out, String text) throws IOException {
    sendWsFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
  }

  private static void sendWsControl(OutputStream out, int opcode, byte[] payload)
      throws IOException {
    sendWsFrame(out, opcode, payload == null ? new byte[0] : payload);
  }

  private static void sendWsClose(OutputStream out, int code, String reason) throws IOException {
    byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
    byte[] payload = new byte[2 + reasonBytes.length];
    payload[0] = (byte) ((code >>> 8) & 0xFF);
    payload[1] = (byte) (code & 0xFF);
    System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.length);
    sendWsFrame(out, 0x8, payload);
  }

  private static void sendWsFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
    synchronized (out) {
      out.write(0x80 | (opcode & 0x0F));
      int len = payload.length;
      if (len < 126) {
        out.write(len);
      } else if (len <= 65535) {
        out.write(126);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
      } else {
        out.write(127);
        for (int shift = 56; shift >= 0; shift -= 8) {
          out.write((int) (((long) len >>> shift) & 0xFF));
        }
      }
      if (len > 0) out.write(payload);
      out.flush();
    }
  }

  private static String extractCookie(String cookieHeader, String name) {
    if (cookieHeader == null) return null;
    for (String part : cookieHeader.split(";")) {
      String trimmed = part.trim();
      int eq = trimmed.indexOf('=');
      if (eq > 0 && trimmed.substring(0, eq).trim().equals(name)) {
        return trimmed.substring(eq + 1).trim();
      }
    }
    return null;
  }

  private static int clampDim(int value, int fallback) {
    return value > 0 && value <= 1000 ? value : fallback;
  }

  // Minimal flat-JSON field extractors (zero external JSON dependencies).
  private static String extractJsonString(String json, String key) {
    if (json == null) return null;
    // Consume runs without recursive backtracking on long base64 paste frames.
    Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]++|\\\\.)*+)\"");
    Matcher m = p.matcher(json);
    if (!m.find()) return null;
    return unescapeJson(m.group(1));
  }

  private static int extractJsonInt(String json, String key, int fallback) {
    long v = extractJsonLong(json, key, fallback);
    return (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) ? (int) v : fallback;
  }

  private static long extractJsonLong(String json, String key, long fallback) {
    if (json == null) return fallback;
    Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
    Matcher m = p.matcher(json);
    if (!m.find()) return fallback;
    try {
      return Long.parseLong(m.group(1));
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static boolean extractJsonBoolean(String json, String key, boolean fallback) {
    if (json == null) return fallback;
    Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
    Matcher m = p.matcher(json);
    return m.find() ? Boolean.parseBoolean(m.group(1)) : fallback;
  }

  private static String unescapeJson(String s) {
    StringBuilder out = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '\\' && i + 1 < s.length()) {
        char next = s.charAt(++i);
        switch (next) {
          case '"' -> out.append('"');
          case '\\' -> out.append('\\');
          case '/' -> out.append('/');
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            if (i + 4 < s.length()) {
              out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
              i += 4;
            }
          }
          default -> out.append(next);
        }
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  // Only the packaged terminal client is public. Never resolve arbitrary request paths.
  private static final Map<String, String> WEB_ASSETS =
      Map.of(
          "/index.html", "text/html",
          "/terminal.js", "text/javascript",
          "/terminal.css", "text/css",
          "/vendor/xterm.js", "text/javascript",
          "/vendor/xterm.css", "text/css",
          "/vendor/addon-fit.js", "text/javascript",
          "/vendor/XTERM-LICENSE", "text/plain");

  private boolean serveAsset(OutputStream out, String path) throws IOException {
    String name = "/".equals(path) ? "/index.html" : path;
    String type = WEB_ASSETS.get(name);
    if (type == null) return false;
    try (InputStream in =
        XtermFrontendProvider.class.getResourceAsStream("/META-INF/espressh/web" + name)) {
      if (in == null) return false;
      // xterm.js generates per-cell styles. Scripts and socket connections remain local.
      String policy = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
          + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'; "
          + "connect-src 'self' ws://127.0.0.1:" + boundPort;
      writeResponseBytes(out, 200, "OK", type + "; charset=utf-8", in.readAllBytes(),
          Map.of("Content-Security-Policy", policy, "X-Content-Type-Options", "nosniff"));
      return true;
    }
  }
}

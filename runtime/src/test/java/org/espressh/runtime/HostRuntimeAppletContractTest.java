package org.espressh.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.espressh.api.IoBindingDto;
import org.espressh.api.JvkSystem;
import org.espressh.api.LaunchRequestDto;
import org.espressh.api.PipeDto;
import org.espressh.api.ProcessInfoDto;
import org.espressh.api.ProcessOutcomeDto;
import org.espressh.api.RuntimeSnapshotDto;
import org.espressh.api.TerminalCreationDto;
import org.espressh.api.TerminalStateDto;
import org.espressh.core.LaunchRequest;
import org.espressh.jbox.JBoxContext;
import org.espressh.jbox.JBoxHost;
import org.espressh.jbox.coreutils.CommandScope;
import org.espressh.jbox.spi.FsContext;
import org.espressh.jbox.tck.AppletContractTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code espressh-runtime} side execution of the shared {@link AppletContractTest} TCK through the
 * Ring 0 {@link JBoxHost} / {@link JBoxContext} adapter, plus Host-specific Fail-Closed and
 * generation-cancellation checks (§4.2).
 */
class HostRuntimeAppletContractTest extends AppletContractTest {

  @Override
  protected int invokeApplet(String name, String[] args, FsContext ctx) throws Exception {
    String[] fullArgs = new String[args.length + 1];
    fullArgs[0] = name;
    System.arraycopy(args, 0, fullArgs, 1, args.length);

    PrintStream out = nonClosingPrintStream(ctx.out());
    PrintStream err = nonClosingPrintStream(ctx.err());
    JBoxContext boxCtx =
        new JBoxContext(
            UNAVAILABLE_SYS,
            ctx.cwd(),
            ctx.env(),
            List.of(),
            null,
            "host",
            ctx.in(),
            out,
            err,
            true,
            null);
    try (var scope = CommandScope.enterIfAbsent(ctx::isInterrupted)) {
      int rc = JBoxHost.dispatch(boxCtx, fullArgs);
      out.flush();
      err.flush();
      return scope.isCancelled() ? 130 : rc;
    }
  }

  @Test
  void staleGenerationInterruptDoesNotCancelNextCommand() {
    CommandScope gen1 = CommandScope.beginManaged(101L);
    try (var entered = CommandScope.enter()) {
      assertTrue(gen1.interruptManaged(101L));
      assertEquals(130, entered.complete(0));
    } finally {
      gen1.endManaged(101L);
    }

    CommandScope gen2 = CommandScope.beginManaged(102L);
    try (var entered = CommandScope.enter()) {
      // Re-delivering previous generation's interrupt must be ignored.
      assertFalse(gen2.interruptManaged(101L));
      assertFalse(gen2.isCancelled());
      assertEquals(0, entered.complete(0));
    } finally {
      gen2.endManaged(102L);
    }
    assertFalse(CommandScope.hasThreadLocalBinding());
  }

  @Test
  void hostRuntimeWhitelistFailsClosedForNetworkAndArbitraryTargets(@TempDir Path temp) {
    for (String disallowed :
        List.of(
            "org.espressh.jbox.JBox:ping",
            "org.espressh.jbox.JBox:ifconfig",
            "org.espressh.jbox.JBox:nc",
            "org.espressh.jbox.JBox:netstat",
            "org.espressh.jbox.net.Ping:main",
            "com.example.ArbitraryApp:main",
            "org.espressh.jbox.JBox")) {
      LaunchRequest req =
          new LaunchRequest("host", List.of(disallowed), temp, Map.of(), List.of());
      assertFalse(
          HostRuntime.isBuiltInJboxRequest(req),
          "HostRuntime must fail closed for non-whitelisted target: " + disallowed);
    }
    LaunchRequest allowed =
        new LaunchRequest(
            "host", List.of("org.espressh.jbox.JBox:wc", "-l"), temp, Map.of(), List.of());
    assertTrue(HostRuntime.isBuiltInJboxRequest(allowed));
  }

  private static PrintStream nonClosingPrintStream(OutputStream target) {
    OutputStream shield =
        new FilterOutputStream(target) {
          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
          }

          @Override
          public void close() throws IOException {
            flush();
          }
        };
    return new PrintStream(shield, false, StandardCharsets.UTF_8);
  }

  private static final JvkSystem UNAVAILABLE_SYS =
      new JvkSystem() {
        private UnsupportedOperationException nope() {
          return new UnsupportedOperationException("coreutils must never call JvkSystem");
        }

        @Override public TerminalCreationDto createTerminal(LaunchRequestDto r) { throw nope(); }
        @Override public void awaitShutdown() { throw nope(); }
        @Override public void requestShutdown() { throw nope(); }
        @Override public TerminalStateDto terminalState() { throw nope(); }
        @Override public boolean tryCloseTerminal() { throw nope(); }
        @Override public boolean kill(long pid) { throw nope(); }
        @Override public RuntimeSnapshotDto runtimeList() { throw nope(); }
        @Override public List<ProcessInfoDto> processList() { throw nope(); }
        @Override public PipeDto openPipe() { throw nope(); }
        @Override public int readIo(long r, byte[] b, int o, int l) { throw nope(); }
        @Override public void writeIo(long w, byte[] b, int o, int l) { throw nope(); }
        @Override public void closeIo(long e) { throw nope(); }
        @Override public long openForegroundGroup() { throw nope(); }
        @Override public void closeForegroundGroup(long g) { throw nope(); }
        @Override public long spawn(LaunchRequestDto r) { throw nope(); }
        @Override public long spawn(LaunchRequestDto r, IoBindingDto io, long g) { throw nope(); }
        @Override public ProcessOutcomeDto waitOutcome(long pid) { throw nope(); }
        @Override public int runApplet(LaunchRequestDto r) { throw nope(); }
      };
}

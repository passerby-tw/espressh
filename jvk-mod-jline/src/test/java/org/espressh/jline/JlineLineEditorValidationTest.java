package org.espressh.jline;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.espressh.jbox.LineEditor;
import org.junit.jupiter.api.Test;

class JlineLineEditorValidationTest {
  private static final class GuardedInput extends InputStream {
    private final ByteArrayInputStream delegate;
    final AtomicBoolean closed = new AtomicBoolean();

    GuardedInput(String text) {
      this.delegate = new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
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
    public boolean markSupported() {
      return delegate.markSupported();
    }

    @Override
    public synchronized void mark(int readlimit) {
      delegate.mark(readlimit);
    }

    @Override
    public synchronized void reset() {
      delegate.reset();
    }

    String remaining() {
      return new String(delegate.readAllBytes(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  private static final class GuardedOutput extends OutputStream {
    final ByteArrayOutputStream delegate = new ByteArrayOutputStream();
    final AtomicBoolean closed = new AtomicBoolean();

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
      closed.set(true);
    }
  }

  @Test
  void terminalEraseEditsSubmittedLineWithoutReadingAhead() throws Exception {
    GuardedInput input = new GuardedInput("echo AB\bC\u007fD\rnext\n");
    try (LineEditor editor = new JlineLineEditorProvider().create(
        input, new GuardedOutput(), LineEditor.OptionalLfConsumer.forStream(input))) {
      assertEquals("echo AD", editor.readLine("esh> "));
      assertEquals("next\n", input.remaining());
    }
  }

  @Test
  void lineByLineHandoffPreservesUnreadBytesForLfAndCrlf() throws Exception {
    JlineLineEditorProvider provider = new JlineLineEditorProvider();

    GuardedInput lfIn = new GuardedInput("esh\necho NESTED_OK\nexit\n");
    GuardedOutput lfOut = new GuardedOutput();
    try (LineEditor editor =
        provider.create(lfIn, lfOut, LineEditor.OptionalLfConsumer.forStream(lfIn))) {
      assertEquals("esh", editor.readLine("esh> "));
      assertEquals("echo NESTED_OK\nexit\n", lfIn.remaining());
    }
    assertFalse(lfIn.closed.get(), "Borrowed input stream must not be closed");
    assertFalse(lfOut.closed.get(), "Borrowed output stream must not be closed");

    GuardedInput crlfIn = new GuardedInput("esh\r\necho NESTED_OK\r\nexit\r\n");
    GuardedOutput crlfOut = new GuardedOutput();
    try (LineEditor editor =
        provider.create(crlfIn, crlfOut, LineEditor.OptionalLfConsumer.forStream(crlfIn))) {
      assertEquals("esh", editor.readLine("esh> "));
      assertEquals("echo NESTED_OK\r\nexit\r\n", crlfIn.remaining());
    }
    assertFalse(crlfIn.closed.get(), "Borrowed input stream must not be closed");
    assertFalse(crlfOut.closed.get(), "Borrowed output stream must not be closed");
  }

  @Test
  void cleanupOnReaderBuildFailureLeavesBorrowedStreamsOpenAndZeroThreads() {
    Set<Long> beforeThreads =
        Thread.getAllStackTraces().keySet().stream().map(Thread::getId).collect(Collectors.toSet());
    GuardedInput in = new GuardedInput("echo hi\n");
    GuardedOutput out = new GuardedOutput();
    JlineLineEditorProvider failingProvider =
        new JlineLineEditorProvider(
            terminal -> {
              throw new IOException("Simulated LineReader construction failure");
            });

    IOException thrown =
        assertThrows(
            IOException.class,
            () -> failingProvider.create(in, out, LineEditor.OptionalLfConsumer.forStream(in)));
    assertTrue(thrown.getMessage().contains("Simulated"));
    assertFalse(in.closed.get(), "Borrowed input must remain open after init failure");
    assertFalse(out.closed.get(), "Borrowed output must remain open after init failure");

    Set<String> leakedJlineThreads =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> !beforeThreads.contains(t.getId()) && t.isAlive())
            .map(Thread::getName)
            .filter(name -> name.toLowerCase().contains("jline") || name.toLowerCase().contains("pump"))
            .collect(Collectors.toSet());
    assertEquals(Set.of(), leakedJlineThreads, "No JLine pump/reader threads may leak");
  }

  @Test
  void ctrlCReturnsInterruptedSentinelAndMidLineEofReturnsNull() throws Exception {
    JlineLineEditorProvider provider = new JlineLineEditorProvider();

    GuardedInput ctrlCIn = new GuardedInput("partial\u0003echo OK\n");
    GuardedOutput out = new GuardedOutput();
    try (LineEditor editor =
        provider.create(ctrlCIn, out, LineEditor.OptionalLfConsumer.forStream(ctrlCIn))) {
      assertEquals(LineEditor.INTERRUPTED, editor.readLine("esh> "));
      assertEquals("echo OK", editor.readLine("esh> "));
      assertNull(editor.readLine("esh> "));
    }
    assertFalse(ctrlCIn.closed.get());
    assertFalse(out.closed.get());

    GuardedInput partialEof = new GuardedInput("unsubmitted_command");
    try (LineEditor editor =
        provider.create(partialEof, out, LineEditor.OptionalLfConsumer.forStream(partialEof))) {
      assertNull(editor.readLine("esh> "), "Unsubmitted partial input at EOF must return null");
    }
    assertFalse(partialEof.closed.get());
  }
}

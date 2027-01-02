package org.espressh.jline;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.espressh.jbox.LineEditor;
import org.espressh.jbox.LineEditorProvider;
import org.jline.keymap.KeyMap;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.jline.utils.NonBlockingInputStream;

/**
 * Optional boot-time JLine {@link LineEditorProvider} ({@code jvk-mod-jline}).
 *
 * <p>Uses {@link DumbTerminal} over a synchronous line-gated {@link NonBlockingInputStream} so
 * JLine spawns zero background {@code pump} threads, reads strictly one byte at a time up to the
 * current line terminator ({@code LF} or {@code CRLF}), never pre-reads bytes belonging to child
 * foreground processes, and never closes borrowed {@code ProcessIo} streams.
 */
public final class JlineLineEditorProvider implements LineEditorProvider {
  public static final String ID = "jline";

  @FunctionalInterface
  interface ReaderFactory {
    LineReader build(Terminal terminal) throws IOException;
  }

  private final ReaderFactory readerFactory;

  public JlineLineEditorProvider() {
    this(JlineLineEditorProvider::defaultReader);
  }

  JlineLineEditorProvider(ReaderFactory readerFactory) {
    this.readerFactory = Objects.requireNonNull(readerFactory);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public LineEditor create(
      InputStream borrowedIn, OutputStream borrowedOut, LineEditor.OptionalLfConsumer optionalLf)
      throws IOException {
    Objects.requireNonNull(borrowedIn);
    Objects.requireNonNull(borrowedOut);
    LineEditor.OptionalLfConsumer lfConsumer =
        optionalLf != null ? optionalLf : LineEditor.OptionalLfConsumer.forStream(borrowedIn);
    VtsNonBlockingInputStream gatedIn = new VtsNonBlockingInputStream(borrowedIn, lfConsumer);
    NonClosingOutputStream safeOut = new NonClosingOutputStream(borrowedOut);
    DumbTerminal terminal =
        new DumbTerminal("esh", Terminal.TYPE_DUMB, gatedIn, safeOut, StandardCharsets.UTF_8);
    try {
      Attributes attrs = terminal.getAttributes();
      attrs.setControlChar(Attributes.ControlChar.VEOF, -1);
      terminal.setAttributes(attrs);
      LineReader reader = readerFactory.build(terminal);
      return new JlineEditor(terminal, reader, gatedIn, safeOut);
    } catch (Throwable failure) {
      try {
        terminal.close();
      } catch (Throwable closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      if (failure instanceof IOException io) throw io;
      if (failure instanceof RuntimeException re) throw re;
      if (failure instanceof Error err) throw err;
      throw new IOException("Failed to initialize JLine reader", failure);
    }
  }

  private static LineReader defaultReader(Terminal terminal) {
    LineReader reader =
        LineReaderBuilder.builder().terminal(terminal).history(new DefaultHistory()).build();
    reader.option(LineReader.Option.DISABLE_EVENT_EXPANSION, true);
    KeyMap<org.jline.reader.Binding> main = reader.getKeyMaps().get(LineReader.MAIN);
    if (main != null) {
      // VTS echoes the erase, but leaves BS and DEL in stdin for the editor.
      main.bind(new Reference(LineReader.BACKWARD_DELETE_CHAR), "\b", "\u007f");
      main.unbind("\u0004");
      // Ensure Ctrl-D is an inert no-op rather than synthesising EOF.
      main.bind(new Reference("redisplay"), "\u0004");
    }
    return reader;
  }

  private static final class JlineEditor implements LineEditor {
    private final DumbTerminal terminal;
    private final LineReader reader;
    private final VtsNonBlockingInputStream gatedIn;
    private final NonClosingOutputStream safeOut;

    JlineEditor(
        DumbTerminal terminal,
        LineReader reader,
        VtsNonBlockingInputStream gatedIn,
        NonClosingOutputStream safeOut) {
      this.terminal = terminal;
      this.reader = reader;
      this.gatedIn = gatedIn;
      this.safeOut = safeOut;
    }

    @Override
    public String readLine(String prompt) throws IOException {
      gatedIn.beginLine();
      try {
        String line = reader.readLine(prompt);
        gatedIn.rethrowIfReadFailed();
        if (gatedIn.sawEofBeforeDelimiter()) {
          return null;
        }
        return line;
      } catch (UserInterruptException interrupted) {
        gatedIn.rethrowIfReadFailed();
        return INTERRUPTED;
      } catch (EndOfFileException eof) {
        gatedIn.rethrowIfReadFailed();
        if (eof.getCause() instanceof IOException ioFailure) {
          throw ioFailure;
        }
        return null;
      } catch (java.io.IOError ioError) {
        gatedIn.rethrowIfReadFailed();
        if (ioError.getCause() instanceof IOException ioFailure) {
          throw ioFailure;
        }
        throw ioError;
      } finally {
        gatedIn.endLine();
      }
    }

    @Override
    public void close() throws IOException {
      try {
        terminal.close();
      } finally {
        safeOut.flush();
      }
    }
  }

  static final class VtsNonBlockingInputStream extends NonBlockingInputStream {
    private final InputStream borrowed;
    private final LineEditor.OptionalLfConsumer optionalLf;
    private int peeked = -2;
    private boolean afterCr;
    private boolean lineActive;
    private boolean lineCompleted;
    private boolean eofBeforeDelimiter;
    private boolean interruptPending;
    private IOException lastReadFailure;

    VtsNonBlockingInputStream(InputStream borrowed, LineEditor.OptionalLfConsumer optionalLf) {
      this.borrowed = borrowed;
      this.optionalLf = optionalLf;
    }

    void beginLine() {
      lineActive = true;
      lineCompleted = false;
      eofBeforeDelimiter = false;
      interruptPending = false;
      lastReadFailure = null;
    }

    void rethrowIfReadFailed() throws IOException {
      if (lastReadFailure != null) {
        throw lastReadFailure;
      }
    }

    void endLine() {
      lineActive = false;
      lineCompleted = true;
      peeked = -2;
    }

    boolean sawEofBeforeDelimiter() {
      return eofBeforeDelimiter;
    }

    @Override
    public int read(long timeout, boolean isPeek) throws IOException {
      if (closed) return EOF;
      if (interruptPending || Thread.interrupted()) {
        interruptPending = false;
        throw new InterruptedIOException();
      }
      if (!lineActive || lineCompleted) {
        return timeout > 0 ? READ_EXPIRED : EOF;
      }
      if (peeked != -2) {
        int v = peeked;
        if (!isPeek) peeked = -2;
        return v;
      }
      if (isPeek && timeout > 0 && borrowed.available() <= 0) {
        long deadline = System.nanoTime() + timeout * 1_000_000L;
        while (borrowed.available() <= 0) {
          if (closed) return EOF;
          if (Thread.interrupted()) throw new InterruptedIOException();
          long remainingNs = deadline - System.nanoTime();
          if (remainingNs <= 0) return READ_EXPIRED;
          try {
            Thread.sleep(Math.min(2L, Math.max(1L, remainingNs / 1_000_000L)));
          } catch (InterruptedException interrupted) {
            throw new InterruptedIOException();
          }
        }
      }
      int b;
      try {
        b = borrowed.read();
        if (afterCr && b == '\n') {
          afterCr = false;
          b = borrowed.read();
        }
      } catch (InterruptedIOException interrupted) {
        throw interrupted;
      } catch (IOException ioFailure) {
        lastReadFailure = ioFailure;
        throw ioFailure;
      }
      if (b < 0) {
        eofBeforeDelimiter = true;
        if (isPeek) peeked = EOF;
        else lineCompleted = true;
        return EOF;
      }
      if (b == 3) {
        afterCr = false;
        if (!isPeek) {
          interruptPending = true;
          lineCompleted = true;
        } else {
          peeked = b;
        }
        return b;
      }
      if (b == '\r') {
        boolean ateLf = optionalLf.consumeLfIfReady();
        afterCr = !ateLf;
        b = '\n';
      } else {
        afterCr = false;
      }
      if (b == '\n') {
        if (!isPeek) {
          lineCompleted = true;
        } else {
          peeked = b;
        }
        return b;
      }
      if (isPeek) {
        peeked = b;
      }
      return b;
    }

    @Override
    public int readBuffered(byte[] b, int off, int len, long timeout) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (len == 0) return 0;
      int c = read(timeout, false);
      if (c < 0) return c;
      b[off] = (byte) c;
      return 1;
    }

    @Override
    public void close() {
      this.closed = true;
      // Borrowed stream belongs to JVK; never close it here.
    }
  }

  private static final class NonClosingOutputStream extends FilterOutputStream {
    NonClosingOutputStream(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      out.flush();
      // Borrowed stream belongs to JVK; never close it here.
    }
  }
}

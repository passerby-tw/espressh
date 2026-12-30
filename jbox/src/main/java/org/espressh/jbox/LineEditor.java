package org.espressh.jbox;

import java.io.IOException;
import java.io.InputStream;

/**
 * Per-shell single-line reader contract. Reads strictly one command or confirmation line per call
 * (treating {@code CRLF} as a single delimiter), leaves unread subsequent bytes in the underlying
 * stream for foreground handoff, and never closes borrowed {@code ProcessIo} streams.
 */
public interface LineEditor extends AutoCloseable {
  /** Sentinel returned when the current line is cancelled via Ctrl-C (SIGINT / {@code 0x03}). */
  String INTERRUPTED = "\u0003";

  /** Atomically consumes an immediately ready {@code '\n'} after {@code '\r'} without lookahead. */
  @FunctionalInterface
  interface OptionalLfConsumer {
    boolean consumeLfIfReady() throws IOException;

    static OptionalLfConsumer forStream(InputStream in) {
      return () -> {
        if (in.markSupported() && in.available() > 0) {
          in.mark(1);
          int next = in.read();
          if (next == '\n') return true;
          if (next >= 0) in.reset();
        }
        return false;
      };
    }
  }

  /**
   * Prints {@code prompt} and reads one line. Returns {@link #INTERRUPTED} on Ctrl-C, or {@code
   * null} on transport EOF (never treating unsubmitted partial bytes before EOF as an entered
   * command).
   */
  String readLine(String prompt) throws IOException;

  @Override
  void close() throws IOException;
}

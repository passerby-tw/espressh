package org.espressh.jbox;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Zero-dependency default {@link LineEditor} backed by {@link ShellInput}. Consumes strictly one
 * line per {@link #readLine(String)} call without spawning background threads or closing borrowed
 * streams.
 */
public final class ShellLineEditor implements LineEditor {
  private final ShellInput input;
  private final PrintStream out;
  private final OptionalLfConsumer optionalLf;

  public ShellLineEditor(
      InputStream borrowedIn, OutputStream borrowedOut, OptionalLfConsumer optionalLf) {
    Objects.requireNonNull(borrowedIn);
    Objects.requireNonNull(borrowedOut);
    this.input = new ShellInput(borrowedIn);
    this.out = new PrintStream(new NonClosingOut(borrowedOut), false, StandardCharsets.UTF_8);
    this.optionalLf =
        optionalLf != null ? optionalLf : OptionalLfConsumer.forStream(borrowedIn);
  }

  @Override
  public String readLine(String prompt) throws IOException {
    if (prompt != null && !prompt.isEmpty()) {
      out.print(prompt);
      out.flush();
    }
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    int value;
    while ((value = input.read()) != -1 && value != '\n' && value != '\r') {
      if (value == 3) {
        line.reset();
        out.println();
        out.flush();
        return INTERRUPTED;
      }
      ShellInput.append(line, value);
    }
    if (value == -1) {
      return null; // Transport EOF never auto-submits partial unentered input.
    }
    if (value == '\r' && optionalLf.consumeLfIfReady()) {
      input.clearAfterCr();
    }
    return line.toString(StandardCharsets.UTF_8);
  }

  @Override
  public void close() {
    out.flush();
    // Borrowed streams remain open under JVK ownership.
  }

  private static final class NonClosingOut extends FilterOutputStream {
    NonClosingOut(OutputStream out) {
      super(out);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      out.write(b, off, len);
    }

    @Override
    public void close() throws IOException {
      out.flush();
    }
  }
}

package org.espressh.jbox.spi;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * Pure-JDK minimal streaming contract for Ring 0 HostRuntime and standalone embedded applets.
 *
 * <p>Standard streams returned by {@link #in()}, {@link #out()}, and {@link #err()} are borrowed
 * from the host and MUST NOT be closed by implementations.
 */
public interface IoContext {
  InputStream in();

  OutputStream out();

  OutputStream err();

  /**
   * Returns {@code true} when the current invocation has been cancelled or interrupted, preserving
   * per-command generation semantics when driven by a managed host.
   */
  boolean isInterrupted();
}

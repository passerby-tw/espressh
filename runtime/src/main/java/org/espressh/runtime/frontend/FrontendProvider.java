package org.espressh.runtime.frontend;

import java.io.IOException;

/**
 * Pluggable Host-infrastructure terminal frontend provider (e.g., {@code awterm} sidecar JVM or
 * {@code xterm} local Web frontend). Managed exclusively by Host boot infrastructure; never exposed
 * to Guest contexts or Ring 0 applets.
 */
public interface FrontendProvider extends AutoCloseable {
  String id();

  boolean isAvailable();

  /** Opens a new terminal window/session and returns its provider-local session ID. */
  long openWindow(String title, int cols, int rows) throws IOException;

  int activeSessionCount();

  @Override
  void close();
}

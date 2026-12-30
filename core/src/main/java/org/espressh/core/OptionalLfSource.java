package org.espressh.core;

import java.io.IOException;

/**
 * Capability implemented by VTS terminal input endpoints so a foreground line reader can atomically
 * consume the {@code '\n'} half of a {@code "\r\n"} delimiter without pre-reading subsequent bytes.
 */
public interface OptionalLfSource {
  boolean consumeLfIfReady() throws IOException;
}

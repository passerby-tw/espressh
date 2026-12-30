package org.espressh.jbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Boot-time SPI for optional interactive {@link LineEditor} implementations (e.g. {@code
 * jvk-mod-jline}). When absent, {@code esh} automatically uses {@link ShellLineEditor}.
 */
public interface LineEditorProvider {
  String id();

  LineEditor create(
      InputStream borrowedIn, OutputStream borrowedOut, LineEditor.OptionalLfConsumer optionalLf)
      throws IOException;
}

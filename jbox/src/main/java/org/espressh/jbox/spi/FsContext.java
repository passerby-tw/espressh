package org.espressh.jbox.spi;

import java.nio.file.Path;
import java.util.Map;

/**
 * Pure-JDK filesystem and environment contract for applets that accept path operands or read
 * logical environment variables. Implementations must resolve relative paths via {@link
 * #resolve(String)} and never rely on JVM {@code user.dir} or {@code System.getenv()}.
 */
public interface FsContext extends IoContext {
  /** Logical working directory for this invocation. */
  Path cwd();

  /** Resolves {@code path} against {@link #cwd()}, never against JVM {@code user.dir}. */
  default Path resolve(String path) {
    return cwd().resolve(path);
  }

  /** Immutable or copy-on-write logical environment snapshot for this invocation. */
  Map<String, String> env();
}

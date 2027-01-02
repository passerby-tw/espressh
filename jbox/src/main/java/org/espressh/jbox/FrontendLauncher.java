package org.espressh.jbox;

/**
 * Shell-only Host callback for requesting an optional terminal frontend ({@code awterm} or {@code
 * xterm}) from JVK's Host infrastructure layer. Never exposed to Ring 0 applets or general Guest
 * JVPs.
 */
@FunctionalInterface
public interface FrontendLauncher {
  String open(String frontendId);
}

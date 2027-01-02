package org.espressh.jbox;

/**
 * Internal shell service for requesting an optional terminal frontend. The Host injects a
 * callback and Guest esh discovers a provider. JVK authorizes each request against the caller.
 */
@FunctionalInterface
public interface FrontendLauncher {
  String open(String frontendId);
}

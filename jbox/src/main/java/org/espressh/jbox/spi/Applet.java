package org.espressh.jbox.spi;

/**
 * Unified pure-Java execution entry point parameterized by the minimal context required by an
 * applet ({@link IoContext} or {@link FsContext}).
 */
@FunctionalInterface
public interface Applet<C extends IoContext> {
  int run(String[] args, C ctx) throws InterruptedException;
}

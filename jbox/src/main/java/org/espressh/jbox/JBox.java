package org.espressh.jbox;

import org.espressh.jbox.guest.GuestJBox;

/**
 * Public entry point preserved for Guest boot plans and applet workers. Ring 0 {@code HostRuntime}
 * invokes {@link JBoxHost} directly without loading {@link GuestJBox}.
 */
public final class JBox {
  private JBox() {}

  public static void main(String[] args) throws Exception {
    GuestJBox.main(args);
  }

  public static int runHost(String[] args, JBoxContext ctx) throws Exception {
    return JBoxHost.run(args, ctx);
  }

  public static int runApplet(String[] args) {
    return GuestJBox.runApplet(args);
  }

  public static int runAppletAt(String[] invocation) {
    return GuestJBox.runAppletAt(invocation);
  }

  public static void beginApplet(long generation) {
    GuestJBox.beginApplet(generation);
  }

  public static boolean interruptApplet(long generation) {
    return GuestJBox.interruptApplet(generation);
  }

  public static void endApplet(long generation) {
    GuestJBox.endApplet(generation);
  }
}

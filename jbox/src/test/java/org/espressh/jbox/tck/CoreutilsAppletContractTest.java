package org.espressh.jbox.tck;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.espressh.jbox.coreutils.CoreutilsRegistry;
import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

/**
 * Pure-JDK {@code espressh-jbox} side execution of the shared {@link AppletContractTest} TCK
 * without any {@code JVK}, {@code JvkSystem}, or {@code runtime} involvement.
 */
class CoreutilsAppletContractTest extends AppletContractTest {
  @Override
  protected int invokeApplet(String name, String[] args, FsContext ctx) throws Exception {
    Applet<FsContext> applet = CoreutilsRegistry.find(name);
    assertNotNull(applet, "Unknown coreutil applet: " + name);
    return applet.run(args, ctx);
  }
}

package org.espressh.bootstrap.frontend;

import org.espressh.api.JvkSystem;
import org.espressh.bootstrap.sys.GuestJvkSystem;
import org.espressh.jbox.FrontendLauncher;

/** Guest-side adapter supplied by the distribution, which packages both JBox and the sys binding. */
public final class GuestFrontendLauncher implements FrontendLauncher {
  @Override
  public String open(String frontendId) {
    if (JvkSystem.current() instanceof GuestJvkSystem sys) {
      return sys.openFrontend(frontendId);
    }
    throw new IllegalStateException("Frontend launcher is unavailable in this session");
  }
}

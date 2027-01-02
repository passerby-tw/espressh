package org.espressh.runtime;

import java.util.Objects;
import org.espressh.core.LaunchRequest;
import org.espressh.core.VirtualTerminalService;
import org.espressh.runtime.frontend.FrontendHost;

/**
 * Package-private Host-infrastructure bridge between {@link JVK} and out-of-process / web {@link
 * org.espressh.runtime.frontend.FrontendProvider} implementations.
 */
final class JvkFrontendHost implements FrontendHost {
  private final JVK kernel;
  private final LaunchRequest shellTemplate;

  JvkFrontendHost(JVK kernel, LaunchRequest shellTemplate) {
    this.kernel = Objects.requireNonNull(kernel, "kernel");
    this.shellTemplate = Objects.requireNonNull(shellTemplate, "shellTemplate");
  }

  @Override
  public AttachedTerminal openTerminal(int columns, int rows) {
    var created =
        kernel.startTerminal(
            1L, shellTemplate, new VirtualTerminalService.Size(columns, rows), 8192);
    var vt = created.terminal();
    return new AttachedTerminal(
        vt.id(),
        vt.frontendId(),
        created.execution().process().pid(),
        kernel.terminals().frontendIo(vt.frontendId()));
  }

  @Override
  public VirtualTerminalService.CloseIntent requestClose(long frontendId) {
    return kernel.terminals().requestClose(frontendId);
  }

  @Override
  public void completeNormalClose(VirtualTerminalService.CloseIntent intent) {
    kernel.closeFrontend(intent);
  }

  @Override
  public void decideClose(VirtualTerminalService.CloseIntent intent, boolean shutdown) {
    kernel
        .terminals()
        .decide(
            intent,
            shutdown
                ? VirtualTerminalService.Decision.SHUTDOWN
                : VirtualTerminalService.Decision.CONTINUE);
  }

  @Override
  public void frontendLost(long frontendId) {
    kernel.frontendLost(frontendId);
  }
}

package org.espressh.runtime.frontend;

import org.espressh.core.VirtualTerminalService;
import org.espressh.vts.FrontendIo;

/**
 * Host-infrastructure-only bridge to JVK/VTS terminal lifecycle. Not part of {@code jvk-api} and
 * never exposed to Ring 0 applets or Ring 3 Guest contexts.
 */
public interface FrontendHost {
  record AttachedTerminal(long terminalId, long frontendId, long rootPid, FrontendIo io) {}

  AttachedTerminal openTerminal(int columns, int rows);

  VirtualTerminalService.CloseIntent requestClose(long frontendId);

  void completeNormalClose(VirtualTerminalService.CloseIntent intent);

  void decideClose(VirtualTerminalService.CloseIntent intent, boolean shutdown);

  void frontendLost(long frontendId);
}

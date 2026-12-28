package org.espressh.jbox;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** One cooperative applet invocation inside this JVM/Context, never a process or signal. */
final class CommandScope implements AutoCloseable {
  // Host JVPs run concurrently on separate threads and bind via ThreadLocal.
  // Guest worker Contexts run one applet at a time and receive interruptApplet() from a Host
  // control thread, so managed begin/interrupt/end also publish activeGuest.
  private static final ThreadLocal<CommandScope> ACTIVE = new ThreadLocal<>();
  private static volatile CommandScope activeGuest;

  private final long generation;
  private final boolean managed;
  private volatile boolean cancelled;
  private boolean entered, finished;

  private CommandScope(long generation, boolean managed) {
    this.generation = generation;
    this.managed = managed;
  }

  static synchronized void begin(long generation) {
    if (generation <= 0) throw new IllegalArgumentException("Invalid applet generation");
    if (activeGuest != null) throw new IllegalStateException("Applet invocation already active");
    CommandScope scope = new CommandScope(generation, true);
    activeGuest = scope;
    ACTIVE.set(scope);
  }

  static synchronized boolean interrupt(long generation) {
    CommandScope scope = activeGuest;
    if (scope == null || scope.generation != generation || scope.finished) return false;
    scope.cancelled = true;
    return true;
  }

  static synchronized void end(long generation) {
    CommandScope scope = activeGuest;
    if (scope == null || scope.generation != generation) return;
    if (scope.entered && !scope.finished)
      throw new IllegalStateException("Applet invocation has not returned");
    activeGuest = null;
    ACTIVE.remove();
  }

  static CommandScope enter() {
    CommandScope scope = activeGuest;
    if (scope == null) scope = ACTIVE.get();
    if (scope == null) {
      scope = new CommandScope(0, false);
      ACTIVE.set(scope);
    }
    if (scope.entered || scope.finished)
      throw new IllegalStateException("Applet invocation already entered");
    scope.entered = true;
    return scope;
  }

  static CommandScope current() {
    CommandScope scope = ACTIVE.get();
    return scope != null ? scope : activeGuest;
  }

  static void check() {
    CommandScope scope = ACTIVE.get();
    if (scope == null) scope = activeGuest;
    if (scope != null) scope.checkCancelled();
    else if (Thread.currentThread().isInterrupted()) throw new Interrupted();
  }

  void cancel() {
    cancelled = true;
  }

  void checkCancelled() {
    if (cancelled || Thread.currentThread().isInterrupted()) throw new Interrupted();
  }

  boolean isCancelled() {
    return cancelled || Thread.currentThread().isInterrupted();
  }

  int complete(int status) {
    synchronized (this) {
      finished = true;
      return isCancelled() ? 130 : status;
    }
  }

  /** Preserve byte data and borrowed-stream ownership; interruption is out of band. */
  static InputStream input(InputStream source) {
    Objects.requireNonNull(source);
    CommandScope scope = ACTIVE.get();
    if (scope == null) scope = activeGuest;
    if (scope == null) return source;
    final CommandScope bound = scope;
    return new InputStream() {
      @Override
      public int read() throws IOException {
        bound.checkCancelled();
        try {
          int value = source.read();
          bound.checkCancelled();
          return value;
        } catch (IOException failure) {
          bound.checkCancelled();
          throw failure;
        }
      }

      @Override
      public int read(byte[] bytes, int offset, int length) throws IOException {
        bound.checkCancelled();
        try {
          int count = source.read(bytes, offset, length);
          bound.checkCancelled();
          return count;
        } catch (IOException failure) {
          // EspressoLibs can translate the Host read abort into plain Guest IOException.
          bound.checkCancelled();
          throw failure;
        }
      }
      // InputStream.close() leaves the borrowed source open.
    };
  }

  @Override
  public void close() {
    synchronized (this) {
      finished = true;
      if (!managed) {
        if (ACTIVE.get() == this) ACTIVE.remove();
        if (activeGuest == this) activeGuest = null;
      }
    }
  }

  static final class Interrupted extends RuntimeException {
    private Interrupted() {
      super(null, null, false, false);
    }
  }
}

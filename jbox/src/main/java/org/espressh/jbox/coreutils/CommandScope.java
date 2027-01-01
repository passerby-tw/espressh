package org.espressh.jbox.coreutils;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Cooperative per-thread cancellation scope for Ring 0 and Ring 3 applet invocations. Holds no
 * mutable cross-process static state; thread-local bindings are always removed on close.
 */
public final class CommandScope implements AutoCloseable {
  private static final ThreadLocal<CommandScope> ACTIVE = new ThreadLocal<>();

  private final long generation;
  private final boolean managed;
  private final boolean nestedHandle;
  private final BooleanSupplier externalCancel;
  private volatile boolean cancelled;
  private boolean entered;
  private boolean finished;

  private CommandScope(
      long generation, boolean managed, boolean nestedHandle, BooleanSupplier externalCancel) {
    this.generation = generation;
    this.managed = managed;
    this.nestedHandle = nestedHandle;
    this.externalCancel = externalCancel;
  }

  public static CommandScope beginManaged(long generation) {
    if (generation <= 0) throw new IllegalArgumentException("Invalid applet generation");
    if (ACTIVE.get() != null) throw new IllegalStateException("Applet invocation already active");
    CommandScope scope = new CommandScope(generation, true, false, null);
    ACTIVE.set(scope);
    return scope;
  }

  public synchronized boolean interruptManaged(long expectedGeneration) {
    if (generation != expectedGeneration || finished) return false;
    cancelled = true;
    return true;
  }

  public synchronized void endManaged(long expectedGeneration) {
    if (generation != expectedGeneration) return;
    if (entered && !finished) {
      if (ACTIVE.get() == this) ACTIVE.remove();
      throw new IllegalStateException("Applet invocation has not returned");
    }
    if (ACTIVE.get() == this) ACTIVE.remove();
  }

  public static CommandScope enter() {
    CommandScope scope = ACTIVE.get();
    if (scope == null) {
      scope = new CommandScope(0, false, false, null);
      ACTIVE.set(scope);
    }
    synchronized (scope) {
      if (scope.entered || scope.finished) {
        throw new IllegalStateException("Applet invocation already entered");
      }
      scope.entered = true;
    }
    return scope;
  }

  /**
   * Enters a scope bound to an external {@link BooleanSupplier} (such as {@code
   * IoContext::isInterrupted}) when called outside a managed {@link #enter()} / {@link
   * #beginManaged(long)} frame. If a scope is already active on the current thread, returns a
   * non-owning handle that leaves the outer scope intact.
   */
  public static CommandScope enterIfAbsent(BooleanSupplier externalCancel) {
    CommandScope existing = ACTIVE.get();
    if (existing != null) {
      return new CommandScope(0, false, true, null);
    }
    CommandScope scope = new CommandScope(0, false, false, externalCancel);
    scope.entered = true;
    ACTIVE.set(scope);
    return scope;
  }

  public static CommandScope current() {
    return ACTIVE.get();
  }

  public static boolean hasThreadLocalBinding() {
    return ACTIVE.get() != null;
  }

  public static void check() {
    CommandScope scope = ACTIVE.get();
    if (scope != null) scope.checkCancelled();
    else if (Thread.currentThread().isInterrupted()) throw new Interrupted();
  }

  public void cancel() {
    cancelled = true;
  }

  public void checkCancelled() {
    if (isCancelled()) throw new Interrupted();
  }

  public boolean isCancelled() {
    return cancelled
        || (externalCancel != null && externalCancel.getAsBoolean())
        || Thread.currentThread().isInterrupted();
  }

  public int complete(int status) {
    synchronized (this) {
      finished = true;
      return isCancelled() ? 130 : status;
    }
  }

  /** Preserve byte data and borrowed-stream ownership; interruption is out of band. */
  public static InputStream input(InputStream source) {
    Objects.requireNonNull(source);
    CommandScope bound = ACTIVE.get();
    if (bound == null) return source;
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
          bound.checkCancelled();
          throw failure;
        }
      }
      // InputStream.close() leaves the borrowed source open.
    };
  }

  @Override
  public void close() {
    if (nestedHandle) {
      return;
    }
    synchronized (this) {
      finished = true;
      if (!managed && ACTIVE.get() == this) {
        ACTIVE.remove();
      }
    }
  }

  public static final class Interrupted extends RuntimeException {
    public Interrupted() {
      super(null, null, false, false);
    }
  }
}

package org.espressh.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.espressh.api.IoBindingDto;
import org.espressh.api.PipeDto;
import org.espressh.api.StreamBindingDto;
import org.espressh.core.*;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.*;

/** Caller-bound projection of JVK's public process interface. Never exports Kernel objects. */
public final class JvkProcessApi implements ProxyObject, AutoCloseable {
  private static final int PIPE_CAPACITY = 65_536;
  private static final int MAX_IO_CHUNK = 65_536;
  private static final int MAX_OPEN_ENDPOINTS = 256;

  private final ProcessTable table;
  private final EspressoRuntimeProvider provider;
  private final Function<String, RuntimeProfile> profiles;
  private final VirtualTerminalService vts;
  private final long caller, terminal;
  private final boolean allowed;
  private final Map<Long, CompletableFuture<Void>> children = new ConcurrentHashMap<>();
  private final AtomicLong nextHandleId = new AtomicLong(1L);
  private final ConcurrentHashMap<Long, OwnedEndpoint> endpoints = new ConcurrentHashMap<>();
  private volatile ForegroundGroup activeGroup;
  private TerminalAppletWorker worker;
  private LaunchRequest workerSnapshot;
  private String dispatcher;
  private volatile boolean closed;
  private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
  private final CompletableFuture<Void> ownedCleanup = new CompletableFuture<>();
  private Thread closingThread;
  private JVK processKernel;
  private volatile ProcessIo effectiveIo;
  private volatile Supplier<Map<String,String>> environmentSnapshot;
  private Runnable processIoAbort = () -> {};
  private final Set<ManagedProcessEndpoint> processEndpoints = ConcurrentHashMap.newKeySet();

  long terminalId() {
    return terminal;
  }

  private JVK terminalKernel;
  private final Set<GuestTerminalEndpoint> frontends = ConcurrentHashMap.newKeySet();

  JvkProcessApi forTerminals(JVK owner) { terminalKernel = owner; processKernel = owner; return this; }

  void bindProcessIo(ProcessIo io, Supplier<Map<String,String>> environment) {
    effectiveIo = io;
    environmentSnapshot = environment;
  }

  void unblockProcessIo() { processIoAbort.run(); }

  CompletableFuture<Void> ownerClosedFuture() { return closeFuture.copy(); }

  synchronized void processAuthorized() {
    if (closed) throw callerStopped();
    if (appletInspection || initKernel != null || shutdownTarget)
      throw denied("Ordinary application process capability not granted to this role");
    if (table.inspect(caller).state() != ProcessState.RUNNING)
      throw denied("Caller is not running");
  }

  void stopChild(long pid) {
    processAuthorized();
    if (processKernel == null || !children.containsKey(pid) || table.inspect(pid).parentPid() != caller)
      throw denied("Not an accepted direct child");
    processKernel.stopOwnedChild(caller, pid);
  }

  void terminalCallerAuthorized() {
    if (closed) throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Caller closed");
    if (terminalKernel == null || table.inspect(caller).state() != ProcessState.RUNNING)
      throw denied("Caller is not a running managed application");
  }

  private synchronized Object createGuestTerminal(int columns, int rows) {
    terminalCallerAuthorized();
    var created = terminalKernel.createGuestTerminal(caller, columns, rows);
    var endpoint = new GuestTerminalEndpoint(this, terminalKernel, vts, created.terminal());
    frontends.add(endpoint);
    return endpoint;
  }

  private JVK initKernel;
  private JVK kernel;
  private boolean shellCaller;
  private String shellDispatcher = "";
  private List<Path> shellClasspath = List.of();
  private boolean shutdownTarget;
  private boolean appletInspection;
  private long inspectionOwner = -1;

  private JvkProcessApi forApplets(JVK owner) {
    kernel = owner;
    terminalKernel = owner;
    appletInspection = true;
    return this;
  }

  public JvkProcessApi(
      ProcessTable table,
      EspressoRuntimeProvider provider,
      Function<String, RuntimeProfile> profiles,
      VirtualTerminalService vts,
      long terminal,
      long caller,
      boolean allowed) {
    this.table = table;
    this.provider = provider;
    this.profiles = profiles;
    this.vts = vts;
    this.terminal = terminal;
    this.caller = caller;
    this.allowed = allowed;
  }

  JvkProcessApi forInit(JVK kernel) {
    this.initKernel = kernel;
    return this;
  }

  JvkProcessApi forShell(JVK kernel) {
    var request = table.inspect(caller).request();
    String entry = request.argv().get(0);
    int separator = entry.indexOf(':');
    return forShell(kernel, separator > 0 ? entry.substring(0, separator) : "", request.classpath());
  }

  private JvkProcessApi forShell(JVK kernel, String dispatcher, List<Path> classpath) {
    this.kernel = kernel;
    shellCaller = true;
    shellDispatcher = dispatcher;
    shellClasspath = List.copyOf(classpath);
    return this;
  }

  boolean shellCaller() { return shellCaller; }

  boolean distributionRole() {
    return initKernel != null || shellCaller || shutdownTarget || appletInspection;
  }

  private JvkProcessApi forShutdown(JVK kernel) {
    this.kernel = kernel;
    shutdownTarget = true;
    return this;
  }

  private void initAuthorized() {
    if (closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Init capability closed");
    }
    if (initKernel == null) {
      throw denied("Init capability not granted");
    }
    if (table.inspect(caller).state() != ProcessState.RUNNING) {
      throw denied("Caller is not running");
    }
  }

  private Object createTerminal(Value request) {
    initAuthorized();
    var shell = snapshot(request);
    rejectLifecycleRedirection(shell);
    var terminal = initKernel.createTerminal(caller, shell);
    return immutable(
        Map.of(
            "terminalId",
            terminal.terminal().id(),
            "rootPid",
            terminal.execution().process().pid()));
  }

  private void awaitShutdown() {
    initAuthorized();
    initKernel.awaitShutdown(caller, closeFuture);
  }

  @Override
  public Object getMember(String name) {
    if (name.equals("createTerminal") && terminalKernel != null) {
      return (ProxyExecutable) a -> {
        if (initKernel != null && a.length == 1) return createTerminal(a[0]);
        if (a.length != 2) throw new IllegalArgumentException("CONFIG_ERROR: expected columns, rows");
        return createGuestTerminal(a[0].asInt(), a[1].asInt());
      };
    }
    if (initKernel != null) {
      if (name.equals("createTerminal")) {
        return (ProxyExecutable)
            a -> {
              requireOne(a);
              return createTerminal(a[0]);
            };
      }
      if (name.equals("awaitShutdown")) {
        return (ProxyExecutable)
            a -> {
              if (a.length != 0) {
                throw new IllegalArgumentException("CONFIG_ERROR: expected no arguments");
              }
              awaitShutdown();
              return null;
            };
      }
    }
    if (shutdownTarget) {
      return name.equals("requestShutdown")
          ? (ProxyExecutable)
              a -> {
                requireNone(a);
                requestShutdown();
                return null;
              }
          : null;
    }
    return switch (name) {
      case "startProcess" -> (ProxyExecutable) a -> {
        requireOne(a);
        try { return startProcess(a[0]); }
        catch (IOException invalid) { throw new UncheckedIOException(invalid); }
      };
      case "kill" -> (ProxyExecutable) a -> {
        requireOne(a);
        if (!a[0].fitsInLong() || a[0].asLong() <= 0)
          throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected a positive PID");
        return kill(a[0].asLong());
      };
      case "runtimeList" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                if (kernel == null) throw denied("Runtime query not granted");
                return runtimeList();
              };
      case "processList" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                return processList();
              };
      case "terminalState" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                return immutable(Map.of("root", vts.root(terminal) == caller));
              };
      case "tryCloseTerminal" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                authorize();
                if (kernel == null) {
                  throw denied("JVK lifecycle not granted");
                }
                return kernel.tryCloseTerminal(caller, terminal);
              };
      case "requestShutdown" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                requestShutdown();
                return null;
              };
      case "openFrontend" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                if (!a[0].isString()) {
                  throw new IllegalArgumentException("CONFIG_ERROR: frontend id must be a string");
                }
                return openFrontend(a[0].asString());
              };
      case "openPipe" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                PipeDto p = openPipe();
                return immutable(Map.of("readEnd", p.readEnd(), "writeEnd", p.writeEnd()));
              };
      case "readIo" ->
          (ProxyExecutable)
              a -> {
                if (a.length != 2 || !a[0].fitsInLong() || !a[1].fitsInInt()) {
                  throw new IllegalArgumentException("CONFIG_ERROR: expected readEnd, maxBytes");
                }
                int requested = a[1].asInt();
                if (requested <= 0 || requested > MAX_IO_CHUNK) {
                  throw new IllegalArgumentException("CONFIG_ERROR: invalid readIo length");
                }
                try {
                  byte[] tmp = new byte[requested];
                  int n = readIo(a[0].asLong(), tmp, 0, requested);
                  byte[] snapshot = n < 0 ? new byte[0] : Arrays.copyOf(tmp, n);
                  return wrapGuestBytes(snapshot);
                } catch (IOException failure) {
                  throw new UncheckedIOException(failure);
                }
              };
      case "writeIo" ->
          (ProxyExecutable)
              a -> {
                if (a.length != 2 || !a[0].fitsInLong()) {
                  throw new IllegalArgumentException("CONFIG_ERROR: expected writeEnd, byte[]");
                }
                try {
                  byte[] chunk = unwrapGuestBytes(a[1]);
                  writeIo(a[0].asLong(), chunk, 0, chunk.length);
                  return null;
                } catch (IOException failure) {
                  throw new UncheckedIOException(failure);
                }
              };
      case "closeIo" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                if (!a[0].fitsInLong()) {
                  throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected endpoint ID");
                }
                closeIo(a[0].asLong());
                return null;
              };
      case "openForegroundGroup" ->
          (ProxyExecutable)
              a -> {
                requireNone(a);
                return openForegroundGroup();
              };
      case "closeForegroundGroup" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                if (!a[0].fitsInLong()) {
                  throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected foreground group ID");
                }
                closeForegroundGroup(a[0].asLong());
                return null;
              };
      case "spawn" ->
          (ProxyExecutable)
              a -> {
                if (a.length == 1) {
                  return spawn(snapshot(a[0]));
                }
                if (a.length == 3) {
                  if (!a[2].fitsInLong()) {
                    throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected long groupId");
                  }
                  return spawn(snapshot(a[0]), snapshotIo(a[1]), a[2].asLong());
                }
                throw new IllegalArgumentException("CONFIG_ERROR: expected 1 or 3 spawn arguments");
              };
      case "waitOutcome" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                return outcome(waitOutcome(a[0].asLong()));
              };
      case "runApplet" ->
          (ProxyExecutable)
              a -> {
                requireOne(a);
                return runApplet(snapshot(a[0]));
              };
      default -> null;
    };
  }

  @Override
  public Object getMemberKeys() {
    return initKernel != null
        ? new String[] {"createTerminal", "awaitShutdown"}
        : shutdownTarget
            ? new String[] {"requestShutdown"}
            : new String[] {
              "createTerminal",
              "runtimeList",
              "processList",
              "kill",
              "openPipe",
              "readIo",
              "writeIo",
              "closeIo",
              "openForegroundGroup",
              "closeForegroundGroup",
              "spawn",
              "startProcess",
              "waitOutcome",
              "runApplet",
              "terminalState",
              "tryCloseTerminal",
              "requestShutdown",
              "openFrontend"
            };
  }

  @Override
  public boolean hasMember(String name) {
    return initKernel != null
        ? Set.of("createTerminal", "awaitShutdown").contains(name)
        : shutdownTarget
            ? name.equals("requestShutdown")
            : Set.of(
                    "createTerminal",
                    "runtimeList",
                    "processList",
                    "kill",
                    "openPipe",
                    "readIo",
                    "writeIo",
                    "closeIo",
                    "openForegroundGroup",
                    "closeForegroundGroup",
                    "spawn",
                    "startProcess",
                    "waitOutcome",
                    "runApplet",
                    "terminalState",
                    "tryCloseTerminal",
                    "requestShutdown",
                    "openFrontend")
                .contains(name);
  }

  @Override
  public void putMember(String key, Value value) {
    throw denied("sys is immutable");
  }

  private static void requireOne(Value[] args) {
    if (args.length != 1) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected one argument");
    }
  }

  private static void requireNone(Value[] args) {
    if (args.length != 0) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected no arguments");
    }
  }

  private void requestShutdown() {
    if (shutdownTarget) {
      if (closed) {
        throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Caller closed");
      }
      if (table.inspect(caller).state() != ProcessState.RUNNING
          || table.inspect(table.inspect(caller).parentPid()).state() != ProcessState.RUNNING
          || vts.foreground(terminal) != table.inspect(caller).parentPid()) {
        throw denied("Caller is not running foreground");
      }
    } else {
      authorize();
    }
    if (kernel == null) {
      throw denied("Shutdown capability not granted");
    }
    kernel.requestShutdown(java.time.Duration.ofSeconds(10));
  }

  String openFrontend(String frontendId) {
    authorize();
    if (!shellCaller || kernel == null) {
      throw denied("Frontend launcher is only granted to esh");
    }
    return kernel.openFrontend(caller, frontendId);
  }

  org.espressh.jbox.FrontendLauncher frontendLauncher() {
    if (!shellCaller || kernel == null) {
      return null;
    }
    return this::openFrontend;
  }

  private synchronized void authorize() {
    if (closed) {
      throw new KernelException(ErrorCode.RESOURCE_CLOSED, "RESOURCE_CLOSED: caller closed");
    }
    if (!allowed) {
      throw denied("Process capability not granted");
    }
    if (table.inspect(caller).state() != ProcessState.RUNNING) {
      throw denied("Caller is not running");
    }
    if (vts.foreground(terminal) != caller) {
      throw denied("Caller is not foreground");
    }
  }

  private static KernelException denied(String message) {
    return new KernelException(ErrorCode.ACCESS_DENIED, "ACCESS_DENIED: " + message);
  }

  private synchronized boolean kill(long pid) {
    synchronized (table) {
      authorize();
      if (kernel == null) throw denied("Stop capability not granted");
      if (pid == 1) throw denied("Use shutdown for PID 1");
      if (pid == caller) throw denied("Use exit for the current shell");
      return kernel.kill(pid);
    }
  }

  public long spawn(LaunchRequest request) {
    synchronized (this) {
      processAuthorized();
      if (!allowed && (!request.runtimeId().equals(table.inspect(caller).request().runtimeId())
          || JavaInvocation.selectsHome(request)))
        throw denied("Ordinary child must use its caller's Guest runtime");
      var prepared = allowed && kernel != null ? kernel.prepareLaunch(request)
          : JavaInvocation.prepare(request, this::profile,
              home -> { throw denied("Guest JavaHome selection requires JVK authority"); });
      request = prepared.request();
      rejectLifecycleRedirection(request);
      var packagedShell = kernel == null ? null : kernel.packagedShell(request, shellDispatcher);
      if (packagedShell != null && request.redirectsOutput())
        throw new KernelException(ErrorCode.CONFIG_ERROR,
            "Output redirection is not supported for lifecycle targets");
      synchronized (table) {
        processAuthorized();
        RuntimeProfile profile = prepared.profile();
        String ownerDispatcher = shellDispatcher;
        boolean distribution = allowed && kernel != null && !ownerDispatcher.isEmpty()
            && kernel.sameDistribution(shellClasspath, request);
        boolean nested = packagedShell != null
            || distribution && request.argv().get(0).equals(ownerDispatcher + ":esh");
        boolean shutdown = distribution && request.argv().get(0).equals(ownerDispatcher + ":shutdown");
        boolean hostChild = provider.canRunHost(request);
        boolean outputApplet =
            distribution
                && ((request.redirectsOutput()
                        && request.argv().get(0).startsWith(ownerDispatcher + ":"))
                    || isInspectionTarget(request, ownerDispatcher));
        var child = table.spawn(caller, request);
        boolean foreground = false;
        try {
          // Output inheritance grants neither terminal input nor foreground/control authority.
          var output = effectiveIo;
          if (output == null) throw denied("Caller IO is not initialized");
          var childApi =
              new JvkProcessApi(table, provider, profiles, vts,
                  nested || shutdown ? terminal : -1, child.pid(), nested);
          if (terminalKernel != null) childApi.forTerminals(terminalKernel);
          if (outputApplet) {
            // The same distribution applet retains its shell's read-only process view.
            // This does not grant terminal input, foreground, spawn, kill or shutdown authority.
            childApi.appletInspection = true;
            childApi.inspectionOwner = caller;
            childApi.kernel = kernel;
          }
          if (nested) childApi.forShell(kernel, ownerDispatcher,
              packagedShell == null ? request.classpath() : packagedShell.classpath());
          if (shutdown) childApi.forShutdown(kernel);
          if (nested) {
            vts.pushForeground(terminal, caller, child.pid());
            foreground = true;
          }
          var execution =
              hostChild
                  ? provider.startHost(
                      child,
                      profile,
                      nested
                          ? vts.processIo(terminal, child.pid())
                          : ProcessIo.background(output.out(), output.err()),
                      childApi)
                  : provider.start(
                      child,
                      profile,
                      nested
                          ? vts.processIo(terminal, child.pid())
                          : ProcessIo.background(output.out(), output.err()),
                      childApi);
          var restored = nested ? execution.cleanupCompletion().whenComplete((unused, failure) -> {
            if (failure == null) {
              try {
                vts.releaseProcessIo(terminal, child.pid());
                vts.foregroundCompleted(terminal, child.pid());
              } catch (KernelException gone) {
                if (gone.code() != ErrorCode.RESOURCE_CLOSED) throw gone;
              }
            }
          }) : execution.cleanupCompletion();
          children.put(child.pid(), restored);
          return child.pid();
        } catch (RuntimeException failure) {
          if (foreground) {
            vts.releaseProcessIo(terminal, child.pid());
            vts.foregroundCompleted(terminal, child.pid());
          }
          if (!child.state().terminal()) {
            child.requestStop();
            child.confirm(ProcessOutcome.failed(ErrorCode.START_FAILED, "Managed start failed"));
          }
          throw failure;
        }
      }
    }
  }

  public ProcessOutcome waitOutcome(long pid) {
    processAuthorized();
    var process = table.inspect(pid);
    if (process.parentPid() != caller) {
      throw denied("Not a direct child");
    }
    var completion = children.get(pid);
    if (completion == null) {
      throw denied("Not an accepted application child");
    }
    try {
      try {
        CompletableFuture.anyOf(completion, closeFuture).get();
      } catch (ExecutionException failure) {
        if (closed || closeFuture.isDone()) {
          throw callerStopped();
        }
        throw failure;
      }
      if (closed || closeFuture.isDone()) {
        throw callerStopped();
      }
      return process.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new KernelException(ErrorCode.SOURCE_CLOSED, "Wait interrupted");
    } catch (ExecutionException failure) {
      throw new KernelException(ErrorCode.START_FAILED, "Child cleanup failed for PID " + pid,
          failure.getCause());
    }
  }

  private Object startProcess(Value value) throws IOException {
    synchronized (this) {
      processAuthorized();
      if (processKernel == null || environmentSnapshot == null)
        throw new IOException("Managed process service is unavailable");
      var current = table.inspect(caller).request();
      RuntimeProfile runtime = profile(current.runtimeId());
      LaunchRequest request = ManagedProcessCommand.parse(value, current, runtime, environmentSnapshot.get());
      Value merge = value.getMember("mergeError");
      if (merge == null || !merge.isBoolean()) throw new IOException("Expected mergeError boolean");
      boolean merged = merge.asBoolean();
      synchronized (table) {
        processAuthorized();
        // Validation above must finish before either a PID or pipe is allocated.
        var child = table.spawn(caller, request);
        ManagedProcessEndpoint.Pipes pipes = null;
        try {
          pipes = new ManagedProcessEndpoint.Pipes(merged);
          var childApi = new JvkProcessApi(table, provider, profiles, vts, -1, child.pid(), false)
              .forTerminals(processKernel);
          childApi.processIoAbort = pipes::abort;
          var execution = provider.start(child, runtime, pipes.childIo(), childApi);
          var endpoint = new ManagedProcessEndpoint(this, child, execution, pipes);
          children.put(child.pid(), execution.cleanupCompletion());
          processEndpoints.add(endpoint);
          // Completed writers already supply EOF. Let the Guest Process alone
          // retain pending output instead of retaining all pipe buffers for the owner lifetime.
          execution.cleanupCompletion().thenRun(() -> processEndpoints.remove(endpoint));
          return endpoint;
        } catch (RuntimeException | Error failure) {
          if (pipes != null) pipes.abort();
          if (!child.state().terminal()) child.confirm(ProcessOutcome.failed(ErrorCode.START_FAILED, "Managed start failed"));
          throw failure;
        }
      }
    }
  }

  public int runApplet(LaunchRequest request) {
    if (request.redirectsOutput()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Output redirection requires a new managed JVP");
    }
    if (JavaInvocation.selectsHome(request)) {
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Explicit Guest JavaHome requires a new managed JVP");
    }
    TerminalAppletWorker selected;
    List<String> argv = new ArrayList<>(request.argv());
    String entry = argv.remove(0);
    int colon = entry.indexOf(':');
    if (colon < 1) {
      throw new KernelException(
          ErrorCode.ENTRY_NOT_FOUND, "ENTRY_NOT_FOUND: missing applet target");
    }
    String className = entry.substring(0, colon), target = entry.substring(colon + 1);
    argv.add(0, target);
    if (Set.of("init", "esh", "shutdown").contains(target)) {
      throw denied("Target cannot run in worker");
    }
    synchronized (this) {
      synchronized (table) {
        authorize();
        if (worker == null) {
          if (workerSnapshot != null) {
            throw new KernelException(
                ErrorCode.RESOURCE_CLOSED, "RESOURCE_CLOSED: worker terminated");
          }
          RuntimeProfile profile = profile(request.runtimeId());
          workerSnapshot = request;
          dispatcher = className;
          var process =
              table.spawn(
                  caller,
                  new LaunchRequest(
                      request.runtimeId(),
                      List.of(className),
                      request.cwd(),
                      request.environment(),
                      request.classpath()));
          var execution =
              provider.startAppletWorker(
                  process,
                  profile,
                  vts.processIo(terminal, process.pid()),
                  new JvkProcessApi(table, provider, profiles, vts, terminal, process.pid(), false)
                      .forApplets(kernel));
          worker = new TerminalAppletWorker(vts, terminal, caller, execution);
        } else if (!compatible(request, className)) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "CONFIG_ERROR: worker launch snapshot mismatch");
        }
        selected = worker;
      }
    }
    try {
      return selected.invoke(argv, request.cwd(), request.environment()).get();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new KernelException(ErrorCode.SOURCE_CLOSED, "Applet wait interrupted");
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof KernelException kernelFailure) {
        throw kernelFailure;
      }
      String message = String.valueOf(cause.getMessage());
      ErrorCode code =
          message.contains("ENTRY_NOT_FOUND:") ? ErrorCode.ENTRY_NOT_FOUND : ErrorCode.START_FAILED;
      throw new KernelException(code, code + ": applet invocation failed: " + message);
    }
  }

  private boolean compatible(LaunchRequest r, String entry) {
    return dispatcher.equals(entry)
        && workerSnapshot.runtimeId().equals(r.runtimeId())
        && workerSnapshot.classpath().equals(r.classpath());
  }

  private Object runtimeList() {
    Object[] rows =
        kernel.runtimeProfiles().stream()
            .map(
                p ->
                    immutable(
                        Map.of(
                            "id",
                            p.id(),
                            "version",
                            p.version(),
                            "vendor",
                            p.vendor(),
                            "javaHome",
                            p.javaHome().toString())))
            .toArray();
    return immutable(
        Map.of(
            "hostVersion",
            System.getProperty("java.version"),
            "hostJavaHome",
            System.getProperty("java.home"),
            "espressoVersion",
            kernel.espressoVersion(),
            "runtimes",
            immutableArray(rows)));
  }

  private static ProxyArray immutableArray(Object[] rows) {
    return new ProxyArray() {
      public Object get(long i) {
        return rows[Math.toIntExact(i)];
      }

      public long getSize() {
        return rows.length;
      }

      public void set(long i, Value value) {
        throw denied("Projection is immutable");
      }
    };
  }

  private Object processList() {
    synchronized (this) {
      if (closed || (!allowed && !appletInspection)) {
        throw denied("Process inspection not granted");
      }
      long foreground = inspectionOwner >= 0 ? inspectionOwner : caller;
      long inspectionTerminal = inspectionOwner >= 0
          ? kernel.processTerminal(inspectionOwner) : terminal;
      boolean terminalOk;
      if (inspectionTerminal >= 0) {
        long currentForeground = vts.foreground(inspectionTerminal);
        terminalOk =
            currentForeground == foreground
                || (inspectionOwner >= 0
                    && (currentForeground == caller
                        || (currentForeground > 0
                            && table.inspect(currentForeground).parentPid() == foreground)));
      } else {
        terminalOk = appletInspection && inspectionOwner >= 0;
      }
      if (table.inspect(caller).state() != ProcessState.RUNNING
          || (inspectionOwner >= 0 && table.inspect(inspectionOwner).state() != ProcessState.RUNNING)
          || !terminalOk) {
        throw denied("Caller is not running foreground");
      }
    }
    Object[] rows =
        table.records().stream()
            .map(
                p ->
                    immutable(
                        Map.of(
                            "terminalId",
                            kernel == null
                                ? (p.pid() == caller ? terminal : -1L)
                                : kernel.processTerminal(p.pid()),
                            "pid",
                            p.pid(),
                            "parentPid",
                            p.parentPid(),
                            "state",
                            p.state().name(),
                            "runtimeId",
                            p.request().runtimeId(),
                            "command",
                            String.join(" ", p.request().argv()))))
            .toArray();
    return new ProxyArray() {
      public Object get(long i) {
        return rows[Math.toIntExact(i)];
      }

      public long getSize() {
        return rows.length;
      }

      public void set(long i, Value value) {
        throw denied("Projection is immutable");
      }
    };
  }

  private RuntimeProfile profile(String id) {
    RuntimeProfile result = profiles.apply(id);
    if (result == null) {
      throw new KernelException(ErrorCode.RUNTIME_NOT_FOUND, "RUNTIME_NOT_FOUND: " + id);
    }
    return result;
  }

  private static KernelException callerStopped() {
    return new KernelException(ErrorCode.SOURCE_CLOSED, "SOURCE_CLOSED: caller stopped");
  }

  public synchronized long workerPid() {
    return worker == null ? -1 : worker.workerPid();
  }

  public void interruptWorker() {
    TerminalAppletWorker w;
    synchronized (this) {
      w = worker;
    }
    if (w != null) {
      w.interrupt();
    }
  }

  org.espressh.api.JvkSystem toHostSystem() {
    JvkProcessApi self = this;
    return new org.espressh.api.JvkSystem() {
      @Override
      public org.espressh.api.TerminalCreationDto createTerminal(
          org.espressh.api.LaunchRequestDto request) {
        synchronized (self) {
          if (initKernel == null) throw denied("Terminal creation not granted");
          var launch = toLaunchRequest(request);
          var created = initKernel.createTerminal(caller, launch);
          return new org.espressh.api.TerminalCreationDto(
              created.terminal().id(), created.execution().process().pid());
        }
      }

      @Override
      public void awaitShutdown() {
        if (initKernel == null) throw denied("Shutdown wait not granted");
        JvkProcessApi.this.awaitShutdown();
      }

      @Override
      public void requestShutdown() {
        JvkProcessApi.this.requestShutdown();
      }

      @Override
      public org.espressh.api.TerminalStateDto terminalState() {
        authorize();
        return new org.espressh.api.TerminalStateDto(vts.root(terminal) == caller);
      }

      @Override
      public boolean tryCloseTerminal() {
        authorize();
        if (kernel == null) throw denied("JVK lifecycle not granted");
        return kernel.tryCloseTerminal(caller, terminal);
      }

      @Override
      public boolean kill(long pid) {
        if (pid <= 0) throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected a positive PID");
        return JvkProcessApi.this.kill(pid);
      }

      @Override
      public org.espressh.api.RuntimeSnapshotDto runtimeList() {
        authorize();
        if (kernel == null) throw denied("Runtime query not granted");
        var list =
            kernel.runtimeProfiles().stream()
                .map(
                    p ->
                        new org.espressh.api.RuntimeInfoDto(
                            p.id(), p.version(), p.vendor(), p.javaHome().toString()))
                .toList();
        return new org.espressh.api.RuntimeSnapshotDto(
            System.getProperty("java.version"),
            System.getProperty("java.home"),
            kernel.espressoVersion(),
            list);
      }

      @Override
      public List<org.espressh.api.ProcessInfoDto> processList() {
        synchronized (self) {
          if (closed || (!allowed && !appletInspection)) {
            throw denied("Process inspection not granted");
          }
          long foreground = inspectionOwner >= 0 ? inspectionOwner : caller;
          long inspectionTerminal =
              inspectionOwner >= 0 ? kernel.processTerminal(inspectionOwner) : terminal;
          boolean terminalOk;
          if (inspectionTerminal >= 0) {
            long currentForeground = vts.foreground(inspectionTerminal);
            terminalOk =
                currentForeground == foreground
                    || (inspectionOwner >= 0
                        && (currentForeground == caller
                            || (currentForeground > 0
                                && table.inspect(currentForeground).parentPid() == foreground)));
          } else {
            terminalOk = appletInspection && inspectionOwner >= 0;
          }
          if (table.inspect(caller).state() != ProcessState.RUNNING
              || (inspectionOwner >= 0
                  && table.inspect(inspectionOwner).state() != ProcessState.RUNNING)
              || !terminalOk) {
            throw denied("Caller is not running foreground");
          }
        }
        return table.records().stream()
            .map(
                p ->
                    new org.espressh.api.ProcessInfoDto(
                        p.pid(),
                        p.parentPid(),
                        kernel == null
                            ? (p.pid() == caller ? terminal : -1L)
                            : kernel.processTerminal(p.pid()),
                        p.state().name(),
                        p.request().runtimeId(),
                        String.join(" ", p.request().argv())))
            .toList();
      }

      @Override
      public PipeDto openPipe() {
        return JvkProcessApi.this.openPipe();
      }

      @Override
      public int readIo(long readEnd, byte[] buffer, int offset, int length) throws IOException {
        return JvkProcessApi.this.readIo(readEnd, buffer, offset, length);
      }

      @Override
      public void writeIo(long writeEnd, byte[] buffer, int offset, int length) throws IOException {
        JvkProcessApi.this.writeIo(writeEnd, buffer, offset, length);
      }

      @Override
      public void closeIo(long endpointId) {
        JvkProcessApi.this.closeIo(endpointId);
      }

      @Override
      public long openForegroundGroup() {
        return JvkProcessApi.this.openForegroundGroup();
      }

      @Override
      public void closeForegroundGroup(long groupId) {
        JvkProcessApi.this.closeForegroundGroup(groupId);
      }

      @Override
      public long spawn(org.espressh.api.LaunchRequestDto request) {
        return JvkProcessApi.this.spawn(toLaunchRequest(request));
      }

      @Override
      public long spawn(
          org.espressh.api.LaunchRequestDto request, IoBindingDto io, long groupId) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(io, "io");
        return JvkProcessApi.this.spawn(toLaunchRequest(request), io, groupId);
      }

      @Override
      public org.espressh.api.ProcessOutcomeDto waitOutcome(long pid) {
        var o = JvkProcessApi.this.waitOutcome(pid);
        return new org.espressh.api.ProcessOutcomeDto(
            o.state().name(),
            o.exitCode(),
            o.error() == null ? "" : o.error().name(),
            o.message() == null ? "" : o.message());
      }

      @Override
      public int runApplet(org.espressh.api.LaunchRequestDto request) {
        LaunchRequest launch = toLaunchRequest(request);
        if (!provider.canRunHost(launch)) {
          return JvkProcessApi.this.runApplet(launch);
        }
        return runHostApplet(launch);
      }

      private int runHostApplet(LaunchRequest request) {
        processAuthorized();
        rejectLifecycleRedirection(request);
        long childPid;
        synchronized (table) {
          processAuthorized();
          RuntimeProfile profile = profile(request.runtimeId());
          var output = effectiveIo;
          if (output == null) throw denied("Caller IO is not initialized");
          var child = table.spawn(caller, request);
          childPid = child.pid();
          boolean foreground = false;
          try {
            var childApi =
                new JvkProcessApi(table, provider, profiles, vts, -1, child.pid(), false);
            childApi.appletInspection = true;
            childApi.inspectionOwner = caller;
            childApi.kernel = kernel;
            vts.pushForeground(terminal, caller, child.pid());
            foreground = true;
            ProcessIo childIo = vts.processIo(terminal, child.pid());
            var execution = provider.startHost(child, profile, childIo, childApi);
            var restored =
                execution
                    .cleanupCompletion()
                    .whenComplete(
                        (unused, failure) -> {
                          if (failure == null) {
                            try {
                              vts.releaseProcessIo(terminal, child.pid());
                              vts.foregroundCompleted(terminal, child.pid());
                            } catch (KernelException gone) {
                              if (gone.code() != ErrorCode.RESOURCE_CLOSED) throw gone;
                            }
                          }
                        });
            children.put(child.pid(), restored);
          } catch (RuntimeException failure) {
            if (foreground) {
              vts.releaseProcessIo(terminal, child.pid());
              vts.foregroundCompleted(terminal, child.pid());
            }
            if (!child.state().terminal()) {
              child.requestStop();
              child.confirm(
                  ProcessOutcome.failed(ErrorCode.START_FAILED, "Host applet start failed"));
            }
            throw failure;
          }
        }
        var outcome = JvkProcessApi.this.waitOutcome(childPid);
        if (outcome.state() == ProcessState.FAILED) {
          throw new KernelException(
              outcome.error() != null ? outcome.error() : ErrorCode.START_FAILED,
              outcome.message());
        }
        return outcome.state() == ProcessState.CANCELLED ? 130 : outcome.exitCode();
      }

      private LaunchRequest toLaunchRequest(org.espressh.api.LaunchRequestDto dto) {
        if (dto.environmentKeys.length != dto.environmentValues.length) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Mismatched environment keys and values");
        }
        Map<String, String> env = new LinkedHashMap<>();
        for (int i = 0; i < dto.environmentKeys.length; i++) {
          env.put(dto.environmentKeys[i], dto.environmentValues[i]);
        }
        List<Path> cp = new ArrayList<>(dto.classpath.length);
        for (String item : dto.classpath) cp.add(Path.of(item));
        return new LaunchRequest(
            dto.runtimeId,
            List.of(dto.argv),
            Path.of(dto.cwd),
            env,
            cp,
            dto.stdoutPath == null ? null : Path.of(dto.stdoutPath),
            dto.stdoutAppend,
            dto.stderrPath == null ? null : Path.of(dto.stderrPath),
            dto.stderrAppend);
      }
    };
  }

  @Override
  public void close() {
    TerminalAppletWorker w;
    ForegroundGroup g;
    boolean first;
    synchronized (this) {
      first = !closed;
      if (first) {
        closed = true;
        closingThread = Thread.currentThread();
        g = activeGroup;
        activeGroup = null;
        if (g != null) g.closed = true;
      } else if (closingThread == Thread.currentThread()) {
        return;
      } else {
        g = null;
      }
      w = worker;
    }
    if (!first) { ownedCleanup.join(); return; }
    // Complete outside the lock, before owned cleanup can block.
    closeFuture.complete(null);
    try {
      for (var ep : endpoints.values()) {
        ep.closeParent();
      }
      endpoints.clear();
      if (g != null) {
        g.abortForOwnerClose();
      }
      for (var endpoint : processEndpoints) endpoint.ownerClosed();
      for (var frontend : frontends) frontend.ownerClosed();
      frontends.clear();
      if (w != null) w.close();
      if (processKernel != null) {
        for (long pid : children.keySet()) {
          if (!table.inspect(pid).state().terminal()) processKernel.stopOwnedChild(caller, pid);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (var completion : children.values()) {
          completion.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }
      }
      if (g != null) {
        g.releaseAnchorForeground();
      }
      processEndpoints.clear();
      ownedCleanup.complete(null);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      var failure = new KernelException(ErrorCode.SOURCE_CLOSED, "Owned child cleanup interrupted", interrupted);
      ownedCleanup.completeExceptionally(failure); throw failure;
    } catch (ExecutionException | TimeoutException failed) {
      var failure = new KernelException(ErrorCode.TIMEOUT, "Owned child cleanup unconfirmed", failed);
      ownedCleanup.completeExceptionally(failure); throw failure;
    } catch (RuntimeException | Error failed) {
      ownedCleanup.completeExceptionally(failed); throw failed;
    }
  }

  private static LaunchRequest snapshot(Value value) {
    String id = value.getMember("runtimeId").asString(), cwd = value.getMember("cwd").asString();
    List<String> argv = strings(value.getMember("argv")),
        keys = strings(value.getMember("environmentKeys")),
        values = strings(value.getMember("environmentValues"));
    if (keys.size() != values.size()) {
      throw new IllegalArgumentException("CONFIG_ERROR: environment lengths differ");
    }
    Map<String, String> env = new LinkedHashMap<>();
    for (int i = 0; i < keys.size(); i++) {
      if (env.put(keys.get(i), values.get(i)) != null) {
        throw new IllegalArgumentException("CONFIG_ERROR: duplicate environment key");
      }
    }
    Path stdoutPath = outputPath(value, "stdoutPath"), stderrPath = outputPath(value, "stderrPath");
    boolean stdoutAppend = outputAppend(value, "stdoutAppend"),
        stderrAppend = outputAppend(value, "stderrAppend");
    if (stdoutAppend && stdoutPath == null || stderrAppend && stderrPath == null)
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Append requires an output path");
    return new LaunchRequest(
        id,
        argv,
        Path.of(cwd),
        env,
        strings(value.getMember("classpath")).stream().map(Path::of).toList(),
        stdoutPath, stdoutAppend, stderrPath, stderrAppend);
  }

  private static Path outputPath(Value value, String name) {
    if (!value.hasMember(name)) return null; // Original six-field projections remain valid.
    Value path = value.getMember(name);
    if (path == null || path.isNull()) return null;
    if (!path.isString() || path.asString().isEmpty())
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid output path: " + name);
    try {
      Path result = Path.of(path.asString());
      if (!result.isAbsolute()) throw new IllegalArgumentException("Expected absolute path");
      return result;
    } catch (IllegalArgumentException invalid) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid output path: " + name, invalid);
    }
  }

  private static boolean outputAppend(Value value, String name) {
    if (!value.hasMember(name)) return false;
    Value append = value.getMember(name);
    if (append == null || !append.isBoolean())
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected boolean: " + name);
    return append.asBoolean();
  }

  private static void rejectLifecycleRedirection(LaunchRequest request) {
    if (!request.redirectsOutput()) return;
    String entry = request.argv().get(0);
    int colon = entry.indexOf(':');
    if (colon > 0 && Set.of("init", "esh", "shutdown").contains(entry.substring(colon + 1)))
      throw new KernelException(ErrorCode.CONFIG_ERROR,
          "Output redirection is not supported for lifecycle targets");
  }

  private static List<String> strings(Value value) {
    if (value == null || !value.hasArrayElements()) {
      throw new IllegalArgumentException("CONFIG_ERROR: expected string array");
    }
    int size = Math.toIntExact(value.getArraySize());
    List<String> result = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      result.add(value.getArrayElement(i).asString());
    }
    return List.copyOf(result);
  }

  private static ProxyObject outcome(ProcessOutcome result) {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("state", result.state().name());
    values.put("exitCode", result.exitCode());
    values.put("error", result.error() == null ? "" : result.error().name());
    values.put("message", result.message());
    return immutable(values);
  }

  private static ProxyObject immutable(Map<String, Object> values) {
    return new ProxyObject() {
      public Object getMember(String key) {
        return values.get(key);
      }

      public Object getMemberKeys() {
        return values.keySet().toArray(String[]::new);
      }

      public boolean hasMember(String key) {
        return values.containsKey(key);
      }

      public void putMember(String key, Value v) {
        throw denied("Projection is immutable");
      }
    };
  }

  private static final class OwnedEndpoint {
    final long id;
    final BytePipe pipe;
    final InputStream parentReader;
    final OutputStream parentWriter;
    final Object ioMonitor = new Object();
    private volatile boolean closed;

    OwnedEndpoint(long id, BytePipe pipe, InputStream parentReader, OutputStream parentWriter) {
      this.id = id;
      this.pipe = pipe;
      this.parentReader = parentReader;
      this.parentWriter = parentWriter;
    }

    synchronized InputStream acquireChildReader() {
      if (closed || parentReader == null) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Invalid or closed pipe read endpoint: " + id);
      }
      try {
        return pipe.acquireReader();
      } catch (IOException closedPipe) {
        throw new KernelException(
            ErrorCode.RESOURCE_CLOSED, "Pipe read endpoint is closed: " + id, closedPipe);
      }
    }

    synchronized OutputStream acquireChildWriter() {
      if (closed || parentWriter == null) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Invalid or closed pipe write endpoint: " + id);
      }
      try {
        return pipe.acquireWriter();
      } catch (IOException closedPipe) {
        throw new KernelException(
            ErrorCode.RESOURCE_CLOSED, "Pipe write endpoint is closed: " + id, closedPipe);
      }
    }

    int read(byte[] buf, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, buf.length);
      if (parentReader == null) {
        throw new IOException("Endpoint " + id + " is not a pipe read endpoint");
      }
      if (closed) throw new IOException("Pipe endpoint closed");
      if (len == 0) return 0;
      synchronized (ioMonitor) {
        if (closed) throw new IOException("Pipe endpoint closed");
        return parentReader.read(buf, off, len);
      }
    }

    void write(byte[] buf, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, buf.length);
      if (parentWriter == null) {
        throw new IOException("Endpoint " + id + " is not a pipe write endpoint");
      }
      if (closed) throw new IOException("Pipe endpoint closed");
      synchronized (ioMonitor) {
        if (closed) throw new IOException("Pipe endpoint closed");
        parentWriter.write(buf, off, len);
      }
    }

    synchronized void closeParent() {
      if (closed) return;
      closed = true;
      if (parentReader != null) {
        try {
          parentReader.close();
        } catch (IOException ignored) {
        }
      }
      if (parentWriter != null) {
        try {
          parentWriter.close();
        } catch (IOException ignored) {
        }
      }
    }
  }

  private final class ForegroundGroup {
    final long groupId;
    final Set<Long> memberPids = ConcurrentHashMap.newKeySet();
    final Set<AutoCloseable> groupHandles = ConcurrentHashMap.newKeySet();
    final Runnable interruptCallback = this::interruptAll;
    private final java.util.concurrent.atomic.AtomicBoolean anchorReleased =
        new java.util.concurrent.atomic.AtomicBoolean();
    volatile long anchorPid = -1L;
    ProcessIo vtIo;
    boolean stdinClaimed;
    volatile boolean interrupted;
    volatile boolean closed;

    ForegroundGroup(long groupId) {
      this.groupId = groupId;
    }

    private void closeAllHandles() {
      for (AutoCloseable handle : groupHandles) {
        try {
          handle.close();
        } catch (Exception ignored) {
        }
      }
    }

    void interruptAll() {
      interrupted = true;
      closeAllHandles();
      long anchor = anchorPid;
      if (anchor > 0) {
        try {
          vts.releaseProcessIo(terminal, anchor);
        } catch (RuntimeException ignored) {
        }
      }
      JVK ownerKernel = processKernel != null ? processKernel : kernel;
      if (ownerKernel != null) {
        for (long pid : memberPids) {
          if (!table.inspect(pid).state().terminal()) {
            try {
              ownerKernel.stopOwnedChild(caller, pid);
            } catch (RuntimeException ignored) {
            }
          }
        }
      }
    }

    void abortPeersOnStartupFailure(long failedPid) {
      closeAllHandles();
      long anchor = anchorPid;
      if (anchor > 0) {
        try {
          vts.releaseProcessIo(terminal, anchor);
        } catch (RuntimeException ignored) {
        }
      }
      JVK ownerKernel = processKernel != null ? processKernel : kernel;
      if (ownerKernel != null) {
        for (long pid : memberPids) {
          if (pid != failedPid && !table.inspect(pid).state().terminal()) {
            try {
              ownerKernel.stopOwnedChild(caller, pid);
            } catch (RuntimeException ignored) {
            }
          }
        }
      }
    }

    void abortForOwnerClose() {
      interrupted = true;
      closeAllHandles();
      long anchor = anchorPid;
      if (anchor > 0) {
        try {
          vts.releaseProcessIo(terminal, anchor);
        } catch (RuntimeException ignored) {
        }
      }
    }

    void releaseAnchorForeground() {
      long anchor = anchorPid;
      if (anchor <= 0 || !anchorReleased.compareAndSet(false, true)) {
        return;
      }
      if (kernel != null) {
        kernel.unregisterGroupInterrupt(anchor, interruptCallback);
      }
      try {
        vts.releaseProcessIo(terminal, anchor);
        if (vts.foreground(terminal) == anchor) {
          vts.foregroundCompleted(terminal, anchor);
        }
      } catch (KernelException gone) {
        if (gone.code() != ErrorCode.RESOURCE_CLOSED) throw gone;
      }
    }

    void finishAndRestoreForeground() {
      try {
        boolean needStop = interrupted;
        if (!needStop) {
          for (long pid : memberPids) {
            if (!table.inspect(pid).state().terminal()) {
              needStop = true;
              break;
            }
          }
        }
        if (needStop) {
          closeAllHandles();
          JVK ownerKernel = processKernel != null ? processKernel : kernel;
          if (ownerKernel != null) {
            for (long pid : memberPids) {
              if (!table.inspect(pid).state().terminal()) {
                try {
                  ownerKernel.stopOwnedChild(caller, pid);
                } catch (RuntimeException ignored) {
                }
              }
            }
          }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        List<Long> unconfirmed = new ArrayList<>();
        for (long pid : memberPids) {
          CompletableFuture<Void> completion = children.get(pid);
          if (completion == null) continue;
          try {
            completion.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
          } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            unconfirmed.add(pid);
          } catch (ExecutionException | TimeoutException failed) {
            unconfirmed.add(pid);
          }
        }
        if (!unconfirmed.isEmpty()) {
          throw new KernelException(
              ErrorCode.TIMEOUT,
              "Unconfirmed foreground group cleanup for PIDs " + unconfirmed);
        }
      } finally {
        releaseAnchorForeground();
      }
    }
  }

  public synchronized PipeDto openPipe() {
    processAuthorized();
    if (endpoints.size() + 2 > MAX_OPEN_ENDPOINTS) {
      throw new KernelException(
          ErrorCode.INVALID_STATE, "Too many open pipe endpoints (limit " + MAX_OPEN_ENDPOINTS + ")");
    }
    BytePipe pipe = new BytePipe(PIPE_CAPACITY);
    final InputStream reader;
    final OutputStream writer;
    try {
      reader = pipe.acquireReader();
      writer = pipe.acquireWriter();
    } catch (IOException impossible) {
      throw new KernelException(ErrorCode.START_FAILED, "Cannot initialize pipe endpoints", impossible);
    }
    long readId = nextHandleId.getAndIncrement();
    long writeId = nextHandleId.getAndIncrement();
    OwnedEndpoint readEp = new OwnedEndpoint(readId, pipe, reader, null);
    OwnedEndpoint writeEp = new OwnedEndpoint(writeId, pipe, null, writer);
    endpoints.put(readId, readEp);
    endpoints.put(writeId, writeEp);
    if (closed) {
      endpoints.remove(readId, readEp);
      endpoints.remove(writeId, writeEp);
      readEp.closeParent();
      writeEp.closeParent();
      throw callerStopped();
    }
    return new PipeDto(readId, writeId);
  }

  public int readIo(long readEnd, byte[] buffer, int offset, int length) throws IOException {
    processAuthorized();
    OwnedEndpoint ep = endpoints.get(readEnd);
    if (ep == null) {
      throw new IOException("Unknown or closed pipe endpoint: " + readEnd);
    }
    return ep.read(buffer, offset, length);
  }

  public void writeIo(long writeEnd, byte[] buffer, int offset, int length) throws IOException {
    processAuthorized();
    OwnedEndpoint ep = endpoints.get(writeEnd);
    if (ep == null) {
      throw new IOException("Unknown or closed pipe endpoint: " + writeEnd);
    }
    ep.write(buffer, offset, length);
  }

  public void closeIo(long endpointId) {
    if (endpointId <= 0) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid pipe endpoint ID");
    }
    OwnedEndpoint ep = endpoints.remove(endpointId);
    if (ep != null) {
      ep.closeParent();
    }
  }

  public synchronized long openForegroundGroup() {
    authorize();
    if (!shellCaller || terminal < 0 || kernel == null || vts.closing(terminal)) {
      throw denied("Foreground group requires a running foreground shell");
    }
    if (activeGroup != null && !activeGroup.closed) {
      throw new KernelException(ErrorCode.INVALID_STATE, "A foreground group is already open");
    }
    long id = nextHandleId.getAndIncrement();
    activeGroup = new ForegroundGroup(id);
    return id;
  }

  public void closeForegroundGroup(long groupId) {
    if (groupId <= 0) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid foreground group ID");
    }
    ForegroundGroup g;
    synchronized (this) {
      g = activeGroup;
      if (g == null || g.groupId != groupId) {
        return;
      }
      activeGroup = null;
      g.closed = true;
    }
    g.finishAndRestoreForeground();
  }

  public long spawn(LaunchRequest request, IoBindingDto io, long groupId) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(io, "io");
    if (groupId < 0) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid foreground group ID");
    }
    if (request.redirectsOutput()) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Redirection must be specified in IoBindingDto when explicit IO bindings are used");
    }
    synchronized (this) {
      processAuthorized();
      ForegroundGroup group = null;
      if (groupId > 0) {
        if (!shellCaller || !allowed || terminal < 0 || kernel == null) {
          throw denied("Foreground group spawn requires foreground shell authority");
        }
        group = activeGroup;
        if (group == null || group.groupId != groupId || group.closed) {
          throw new KernelException(ErrorCode.INVALID_STATE, "Unknown or closed foreground group: " + groupId);
        }
        if (group.interrupted) {
          throw new KernelException(ErrorCode.SOURCE_CLOSED, "Foreground group interrupted");
        }
      }
      if (!allowed
          && (!request.runtimeId().equals(table.inspect(caller).request().runtimeId())
              || JavaInvocation.selectsHome(request))) {
        throw denied("Ordinary child must use its caller's Guest runtime");
      }
      if (kernel != null && kernel.packagedShell(request, shellDispatcher) != null) {
        throw new KernelException(
            ErrorCode.CONFIG_ERROR, "Terminal lifecycle target cannot use explicit IO bindings");
      }
      rejectDisallowedBoundTarget(request);

      boolean hostChild = provider.canRunHost(request);
      RuntimeProfile profile;
      if (hostChild) {
        profile = profile(request.runtimeId());
      } else {
        var prepared =
            allowed && kernel != null
                ? kernel.prepareLaunch(request)
                : JavaInvocation.prepare(
                    request,
                    this::profile,
                    home -> {
                      throw denied("Guest JavaHome selection requires JVK authority");
                    });
        request = prepared.request();
        profile = prepared.profile();
      }
      rejectDisallowedBoundTarget(request);

      Path outFile =
          StreamBindingDto.FILE.equals(io.stdout.mode)
              ? resolveBoundFilePath(request.cwd(), io.stdout.path, "stdout")
              : null;
      Path errFile =
          StreamBindingDto.FILE.equals(io.stderr.mode)
              ? resolveBoundFilePath(request.cwd(), io.stderr.path, "stderr")
              : null;
      LaunchRequest effectiveRequest =
          (outFile == null && errFile == null)
              ? request
              : new LaunchRequest(
                  request.runtimeId(),
                  request.argv(),
                  request.cwd(),
                  request.environment(),
                  request.classpath(),
                  outFile,
                  outFile != null && io.stdout.append,
                  errFile,
                  errFile != null && io.stderr.append);

      List<AutoCloseable> acquiredHandles = new ArrayList<>(3);
      boolean handedOff = false;
      try {
        InputStream customIn = resolveBoundInput(effectiveRequest.cwd(), io.stdin, acquiredHandles);
        OutputStream customOut = resolveBoundOutput(io.stdout, acquiredHandles);
        OutputStream customErr = resolveBoundOutput(io.stderr, acquiredHandles);

        synchronized (table) {
          processAuthorized();
          if (group != null) {
            if (group.closed || group.interrupted) {
              throw new KernelException(ErrorCode.SOURCE_CLOSED, "Foreground group interrupted");
            }
            if (vts.closing(terminal)) {
              throw new KernelException(ErrorCode.RESOURCE_CLOSED, "Terminal closing");
            }
            long expectedFg = group.anchorPid < 0 ? caller : group.anchorPid;
            if (vts.foreground(terminal) != expectedFg) {
              throw denied("Caller does not own terminal foreground");
            }
            if (StreamBindingDto.INHERIT.equals(io.stdin.mode)) {
              if (group.stdinClaimed) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR,
                    "At most one member of a foreground group may inherit terminal stdin");
              }
              group.stdinClaimed = true;
            }
          } else if ((customOut == null || customErr == null) && effectiveIo == null) {
            throw denied("Caller IO is not initialized");
          }

          var child = table.spawn(caller, effectiveRequest);
          boolean anchoredHere = false;
          try {
            if (group != null) {
              group.memberPids.add(child.pid());
              group.groupHandles.addAll(acquiredHandles);
              if (group.anchorPid < 0) {
                group.anchorPid = child.pid();
                kernel.registerGroupInterrupt(child.pid(), group.interruptCallback);
                vts.pushForeground(terminal, caller, child.pid());
                group.vtIo = vts.processIo(terminal, child.pid());
                anchoredHere = true;
              }
            }

            InputStream finalIn;
            if (customIn != null) {
              finalIn = customIn;
            } else if (group != null) {
              finalIn =
                  ProcessIo.borrowed(
                          group.vtIo.in(),
                          OutputStream.nullOutputStream(),
                          OutputStream.nullOutputStream())
                      .in();
            } else {
              finalIn = InputStream.nullInputStream();
            }

            OutputStream inheritedOut = group != null ? group.vtIo.out() : effectiveIo.out();
            OutputStream inheritedErr = group != null ? group.vtIo.err() : effectiveIo.err();
            OutputStream finalOut =
                customOut != null ? customOut : ProcessIo.borrowOutput(inheritedOut);
            OutputStream finalErr =
                customErr != null ? customErr : ProcessIo.borrowOutput(inheritedErr);
            ProcessIo childIo = new ProcessIo(finalIn, finalOut, finalErr);

            boolean distribution =
                allowed
                    && kernel != null
                    && !shellDispatcher.isEmpty()
                    && kernel.sameDistribution(shellClasspath, effectiveRequest);
            boolean inspectionApplet =
                distribution && isInspectionTarget(effectiveRequest, shellDispatcher);

            var childApi =
                new JvkProcessApi(table, provider, profiles, vts, -1, child.pid(), false);
            if (terminalKernel != null) childApi.forTerminals(terminalKernel);
            if (inspectionApplet) {
              childApi.appletInspection = true;
              childApi.inspectionOwner = caller;
              childApi.kernel = kernel;
            }
            List<AutoCloseable> abortHandles = List.copyOf(acquiredHandles);
            childApi.processIoAbort =
                () -> {
                  for (AutoCloseable h : abortHandles) {
                    try {
                      h.close();
                    } catch (Exception ignored) {
                    }
                  }
                };

            var execution =
                hostChild
                    ? provider.startHost(child, profile, childIo, childApi)
                    : provider.start(child, profile, childIo, childApi);
            handedOff = true;
            children.put(child.pid(), execution.cleanupCompletion());

            if (group != null) {
              ForegroundGroup watchedGroup = group;
              long childPid = child.pid();
              var ready = execution.readyCompletion();
              ready.whenComplete(
                  (unused, failure) -> {
                    if (failure == null) return;
                    ProcessState st = child.state();
                    if (st == ProcessState.STARTING || st == ProcessState.FAILED) {
                      kernel.dispatchControl(
                          () -> watchedGroup.abortPeersOnStartupFailure(childPid));
                    }
                  });
              execution
                  .cleanupCompletion()
                  .whenComplete(
                      (unused, failure) -> {
                        if (failure != null) {
                          kernel.dispatchControl(
                              () -> watchedGroup.abortPeersOnStartupFailure(childPid));
                          return;
                        }
                        var outcome = child.outcome().orElse(null);
                        if (outcome != null
                            && outcome.state() == ProcessState.FAILED
                            && (ready.isCompletedExceptionally()
                                || outcome.error() == ErrorCode.ENTRY_NOT_FOUND)) {
                          kernel.dispatchControl(
                              () -> watchedGroup.abortPeersOnStartupFailure(childPid));
                        }
                      });
            }
            return child.pid();
          } catch (RuntimeException | Error startFailure) {
            if (group != null) {
              group.memberPids.remove(child.pid());
              group.groupHandles.removeAll(acquiredHandles);
              if (anchoredHere) {
                group.anchorPid = -1L;
                group.vtIo = null;
                kernel.unregisterGroupInterrupt(child.pid(), group.interruptCallback);
                try {
                  vts.releaseProcessIo(terminal, child.pid());
                  if (vts.foreground(terminal) == child.pid()) {
                    vts.foregroundCompleted(terminal, child.pid());
                  }
                } catch (RuntimeException ignored) {
                }
              }
            }
            if (!child.state().terminal()) {
              child.requestStop();
              child.confirm(
                  ProcessOutcome.failed(ErrorCode.START_FAILED, "Managed start failed"));
            }
            throw startFailure;
          }
        }
      } finally {
        if (!handedOff) {
          for (AutoCloseable h : acquiredHandles) {
            try {
              h.close();
            } catch (Exception ignored) {
            }
          }
        }
      }
    }
  }

  private InputStream resolveBoundInput(
      Path cwd, StreamBindingDto spec, List<AutoCloseable> acquired) {
    return switch (spec.mode) {
      case StreamBindingDto.INHERIT -> null;
      case StreamBindingDto.NULL -> InputStream.nullInputStream();
      case StreamBindingDto.PIPE -> {
        OwnedEndpoint ep = endpoints.get(spec.endpointId);
        if (ep == null) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Unknown or closed pipe endpoint: " + spec.endpointId);
        }
        InputStream reader = ep.acquireChildReader();
        acquired.add(reader);
        yield reader;
      }
      case StreamBindingDto.FILE -> {
        if (spec.append) {
          throw new KernelException(ErrorCode.CONFIG_ERROR, "stdin FILE binding cannot use append");
        }
        Path file = resolveBoundFilePath(cwd, spec.path, "stdin");
        try {
          InputStream in = Files.newInputStream(file);
          acquired.add(in);
          yield in;
        } catch (IOException | SecurityException failure) {
          throw new KernelException(
              ErrorCode.START_FAILED, "Cannot open redirected stdin: " + failure.getMessage(), failure);
        }
      }
      default ->
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Unsupported stdin binding mode: " + spec.mode);
    };
  }

  private OutputStream resolveBoundOutput(StreamBindingDto spec, List<AutoCloseable> acquired) {
    return switch (spec.mode) {
      case StreamBindingDto.INHERIT -> null;
      case StreamBindingDto.NULL, StreamBindingDto.FILE -> OutputStream.nullOutputStream();
      case StreamBindingDto.PIPE -> {
        OwnedEndpoint ep = endpoints.get(spec.endpointId);
        if (ep == null) {
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Unknown or closed pipe endpoint: " + spec.endpointId);
        }
        OutputStream writer = ep.acquireChildWriter();
        acquired.add(writer);
        yield writer;
      }
      default ->
          throw new KernelException(
              ErrorCode.CONFIG_ERROR, "Unsupported output binding mode: " + spec.mode);
    };
  }

  private static Path resolveBoundFilePath(Path cwd, String raw, String streamName) {
    if (raw == null || raw.isEmpty()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Empty path for " + streamName);
    }
    try {
      return cwd.resolve(raw).toAbsolutePath().normalize();
    } catch (RuntimeException invalid) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR, "Invalid file path for " + streamName + ": " + raw, invalid);
    }
  }

  private static void rejectDisallowedBoundTarget(LaunchRequest request) {
    if (request.argv().isEmpty()) return;
    String first = request.argv().get(0);
    String target = null;
    List<String> tail = List.of();
    int colon = first.indexOf(':');
    if (colon > 0) {
      target = first.substring(colon + 1);
      tail = request.argv().subList(1, request.argv().size());
    } else if ("org.espressh.jbox.JBox".equals(first) && request.argv().size() >= 2) {
      target = request.argv().get(1);
      tail = request.argv().subList(2, request.argv().size());
    }
    if (target == null) return;
    if (Set.of("init", "esh", "shutdown").contains(target)) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Terminal lifecycle target cannot use explicit IO bindings: " + target);
    }
    if ("top".equals(target) && !tail.equals(List.of("-b", "-n", "1"))) {
      throw new KernelException(
          ErrorCode.CONFIG_ERROR,
          "Interactive top cannot use explicit IO bindings; use 'top -b -n 1'");
    }
  }

  private static boolean isInspectionTarget(LaunchRequest request, String ownerDispatcher) {
    if (request.argv().isEmpty()) return false;
    String first = request.argv().get(0);
    if (first.equals(ownerDispatcher + ":ps") || first.equals(ownerDispatcher + ":top")) {
      return true;
    }
    return first.equals(ownerDispatcher)
        && request.argv().size() >= 2
        && ("ps".equals(request.argv().get(1)) || "top".equals(request.argv().get(1)));
  }

  private static IoBindingDto snapshotIo(Value value) {
    if (value == null || !value.hasMembers()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Expected IoBindingDto object");
    }
    return new IoBindingDto(
        snapshotStreamBinding(value.getMember("stdin"), "stdin"),
        snapshotStreamBinding(value.getMember("stdout"), "stdout"),
        snapshotStreamBinding(value.getMember("stderr"), "stderr"));
  }

  private static StreamBindingDto snapshotStreamBinding(Value value, String name) {
    if (value == null || value.isNull() || !value.hasMembers()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Missing stream binding: " + name);
    }
    Value modeVal = value.getMember("mode");
    if (modeVal == null || !modeVal.isString()) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Missing mode on stream binding: " + name);
    }
    String mode = modeVal.asString();
    Value pathVal = value.hasMember("path") ? value.getMember("path") : null;
    String path = (pathVal == null || pathVal.isNull()) ? null : pathVal.asString();
    Value appendVal = value.hasMember("append") ? value.getMember("append") : null;
    boolean append = appendVal != null && !appendVal.isNull() && appendVal.asBoolean();
    Value endVal = value.hasMember("endpointId") ? value.getMember("endpointId") : null;
    long endpointId = (endVal == null || endVal.isNull()) ? 0L : endVal.asLong();
    try {
      return new StreamBindingDto(mode, path, append, endpointId);
    } catch (IllegalArgumentException invalid) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, invalid.getMessage(), invalid);
    }
  }

  private static Object wrapGuestBytes(byte[] snapshot) {
    return com.oracle.truffle.espresso.runtime.staticobject.StaticObject.wrap(
        snapshot, com.oracle.truffle.espresso.runtime.EspressoContext.get(null).getMeta());
  }

  private static byte[] unwrapGuestBytes(Value value) throws IOException {
    var context = com.oracle.truffle.espresso.runtime.EspressoContext.get(null);
    Object receiver = context.getEnv().asGuestValue(value);
    if (!(receiver instanceof com.oracle.truffle.espresso.runtime.staticobject.StaticObject array)
        || array.isForeignObject()
        || array.getKlass() != context.getMeta()._byte_array
        || array.length(context.getLanguage()) > MAX_IO_CHUNK) {
      throw new IOException("Invalid pipe byte chunk");
    }
    return (byte[]) array.cloneWrappedArray(context.getLanguage());
  }
}

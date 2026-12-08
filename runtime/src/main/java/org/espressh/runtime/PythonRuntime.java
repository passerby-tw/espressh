package org.espressh.runtime;

import java.io.FilterInputStream;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import org.espressh.core.ErrorCode;
import org.espressh.core.KernelException;
import org.espressh.core.LaunchRequest;
import org.espressh.core.ProcessIo;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Fixed-policy GraalPy entry. Execution, foreground and cleanup remain owned by the JVP. */
final class PythonRuntime {
  private static final String PYTHON = "python";
  private static final Source ENTRY = Source.newBuilder(PYTHON, """
      def _espressh_entry(mode, source):
          import sys
          import __main__
          from traceback import print_exc
          from builtins import KeyboardInterrupt, SystemExit, BaseException
          main = vars(__main__)
          main.pop('_espressh_entry', None)
          try:
              if mode == "VERSION":
                  print("Python " + sys.version.split()[0])
              elif mode == "REPL":
                  import ast
                  from code import InteractiveConsole
                  compounds = (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef, ast.If,
                               ast.For, ast.AsyncFor, ast.While, ast.With, ast.AsyncWith,
                               ast.Try, ast.TryStar, ast.Match)

                  class Console(InteractiveConsole):
                      def push(self, line):
                          if line:
                              source = '\\n'.join([*self.buffer, line])
                              try:
                                  statements = ast.parse(source).body
                              except (SyntaxError, ValueError, OverflowError):
                                  pass
                              else:
                                  # GraalPy may accept a complete suite without its final
                                  # blank line. Keep collecting the interactive suite.
                                  if len(statements) == 1 and isinstance(statements[0], compounds):
                                      self.buffer.append(line)
                                      return True
                          return super().push(line)

                  main["exit"] = main["quit"] = sys.exit
                  sys.path.insert(0, '')
                  Console(main, filename="<stdin>").interact(banner="", exitmsg="")
              elif mode == "COMMAND":
                  sys.path.insert(0, '')
                  exec(compile(source, "<string>", "exec"), main)
              else:
                  from os import path
                  from runpy import run_path
                  sys.path.insert(0, path.dirname(path.abspath(source)))
                  run_path(source, run_name="__main__")
              return 0
          except KeyboardInterrupt:
              print_exc()
              return 130
          except SystemExit as failure:
              value = failure.code
              if value is None:
                  return 0
              if isinstance(value, int):
                  return value & 255
              print(value, file=sys.stderr)
              return 1
          except BaseException:
              print_exc()
              return 1

      _espressh_entry
      """, "<espressh-python>").internal(true).buildLiteral();

  private PythonRuntime() {}

  enum Mode { VERSION, REPL, COMMAND, SCRIPT }

  record Invocation(Mode mode, String source, List<String> argv) {}

  static Invocation parse(LaunchRequest request) {
    List<String> words = request.argv().subList(1, request.argv().size());
    if (words.isEmpty()) {
      if (request.redirectsOutput()) throw invalid("Python REPL does not support output redirection");
      return new Invocation(Mode.REPL, "", List.of(""));
    }
    String head = words.get(0);
    if (head.equals("--version")) {
      if (words.size() != 1) throw invalid("python --version does not take arguments");
      return new Invocation(Mode.VERSION, "", List.of(""));
    }
    if (head.equals("-c")) {
      if (words.size() < 2) throw invalid("python -c requires code");
      var argv = new java.util.ArrayList<String>();
      argv.add("-c");
      argv.addAll(words.subList(2, words.size()));
      return new Invocation(Mode.COMMAND, words.get(1), List.copyOf(argv));
    }
    if (head.startsWith("-") || !head.endsWith(".py"))
      throw invalid("Use python, python --version, python -c <code>, or python <script.py>");
    try { Path.of(head); }
    catch (InvalidPathException invalid) {
      throw new KernelException(ErrorCode.CONFIG_ERROR, "Invalid Python script path", invalid);
    }
    return new Invocation(Mode.SCRIPT, head, List.copyOf(words));
  }

  private static KernelException invalid(String message) {
    return new KernelException(ErrorCode.CONFIG_ERROR, message);
  }

  static Engine newEngine() {
    Engine engine;
    try {
      engine = Engine.newBuilder(PYTHON).useSystemProperties(false).build();
    } catch (IllegalArgumentException missing) {
      throw new KernelException(ErrorCode.COMMAND_NOT_AVAILABLE,
          "Python runtime is not installed", missing);
    }
    try {
      if (!engine.getLanguages().containsKey(PYTHON))
        throw new KernelException(ErrorCode.COMMAND_NOT_AVAILABLE,
            "Python runtime is not installed");
      PythonInterruptInstrument.lookup(engine);
      return engine;
    } catch (RuntimeException | Error failure) {
      try { engine.close(); }
      catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  static Context create(Engine engine, Invocation invocation, LaunchRequest request, ProcessIo io) {
    // The VT input queue also serves the parent shell after Python exits.
    var input = new FilterInputStream(io.in()) {
      @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        return super.read(buffer, offset, Math.min(length, 1));
      }
      // Channels.newChannel otherwise loops over short reads while more input is available.
      @Override public int available() { return 0; }
      @Override public void close() {}
    };
    return Context.newBuilder(PYTHON)
        .engine(engine)
        .allowExperimentalOptions(true)
        .allowIO(IOAccess.ALL)
        .allowCreateThread(true)
        .allowNativeAccess(false)
        .allowCreateProcess(false)
        .allowHostAccess(HostAccess.EXPLICIT)
        .allowHostClassLoading(false)
        .allowHostClassLookup(name -> false)
        .allowValueSharing(false)
        .allowPolyglotAccess(PolyglotAccess.newBuilder().allowBindingsAccess(PYTHON).build())
        .allowEnvironmentAccess(EnvironmentAccess.NONE)
        .environment(request.environment())
        .currentWorkingDirectory(request.cwd())
        .useSystemExit(false)
        .arguments(PYTHON, invocation.argv().toArray(String[]::new))
        .in(input)
        .out(io.out())
        .err(io.err())
        .option("python.PosixModuleBackend", "java")
        .option("python.AllowSignalHandlers", "false")
        .option("python.IgnoreEnvironmentFlag", "true")
        .option("python.NoSiteFlag", "true")
        .option("python.NoUserSiteFlag", "true")
        .option("python.UnbufferedIO", "true")
        .option("python.StandardStreamEncoding", "utf-8")
        .option("python.TerminalIsInteractive", Boolean.toString(invocation.mode() == Mode.REPL))
        .build();
  }

  static final class Session {
    private final Context context;
    private final Invocation invocation;
    private final ProcessIo io;
    private final Object sys;
    private final Runnable interruptInput;
    private final Runnable clearInterrupt;
    private final PythonInterruptInstrument instrument;
    private PythonInterruptInstrument.Target target;
    private boolean pending;
    private boolean finished;
    private boolean interruptDelivered;

    Session(Context context, Invocation invocation, ProcessIo io, Object sys, Runnable interruptInput,
            Runnable clearInterrupt) {
      this.context = context;
      this.invocation = invocation;
      this.io = io;
      this.sys = sys;
      this.interruptInput = interruptInput;
      this.clearInterrupt = clearInterrupt;
      instrument = PythonInterruptInstrument.lookup(context.getEngine());
    }

    int run() throws IOException {
      context.enter();
      try {
        context.getPolyglotBindings().putMember("sys", sys);
        context.initialize(PYTHON);
        var entry = context.eval(ENTRY);
        synchronized (this) {
          target = instrument.target();
          if (pending) sendInterrupt(false);
        }
        return entry.execute(invocation.mode().name(), invocation.source()).asInt();
      } catch (PolyglotException failure) {
        // A queued Ctrl-C can arrive just before the Python launcher enters its try block.
        if (interruptDelivered && failure.isGuestException() && !failure.isInternalError()
            && !failure.isCancelled() && !failure.isExit()) {
          var guest = failure.getGuestObject();
          var type = guest == null ? null : guest.getMetaObject();
          if (type != null && type.getMetaSimpleName().equals("KeyboardInterrupt")) {
            io.err().write("KeyboardInterrupt\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            io.err().flush();
            return 130;
          }
        }
        throw failure;
      } finally {
        synchronized (this) {
          finished = true;
          target = null;
          pending = false;
          clearInterrupt.run();
        }
        context.leave();
      }
    }

    synchronized void interrupt() {
      if (finished || pending) return;
      pending = true;
      if (target != null) sendInterrupt(true);
    }

    private void sendInterrupt(boolean wakeInput) {
      instrument.interrupt(target, this::acknowledgeInterrupt);
      if (wakeInput) interruptInput.run();
    }

    private synchronized boolean acknowledgeInterrupt() {
      if (finished || !pending) return false;
      pending = false;
      interruptDelivered = true;
      clearInterrupt.run();
      return true;
    }
  }
}

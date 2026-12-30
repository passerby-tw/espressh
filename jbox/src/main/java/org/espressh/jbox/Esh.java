package org.espressh.jbox;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import org.espressh.api.JvkSystem;

/** Managed shell: parsing and shell-local state stay here; execution goes through sys. */
public final class Esh {
  private Esh() {}

  public static void run(String[] args, JBoxContext ctx) throws Exception {
    var sys = ctx.sys();
    var out = ctx.out();
    var err = ctx.err();
    String homeValue = ctx.env().get("HOME");
    Path home = (homeValue == null || homeValue.isBlank()) ? ctx.cwd() : Path.of(homeValue);
    var state =
        new ShellState(
            ctx.cwd(), home, ctx.env(), ctx.classpath(), ctx.distribution(), ctx.runtimeId());
    boolean nested = !rootTerminal(sys);
    if (!nested) {
      systemConfig("profile", state);
      userConfig("esh_profile", state);
    }
    systemConfig("eshrc", state);
    userConfig(".eshrc", state);
    var resolver = new CommandResolver();
    boolean ownsEditor = ctx.lineEditor() == null;
    LineEditor editor =
        ownsEditor
            ? new ShellLineEditor(
                ctx.in(), ctx.out(), LineEditor.OptionalLfConsumer.forStream(ctx.in()))
            : ctx.lineEditor();
    try {
      while (true) {
        String read = editor.readLine("esh> ");
        if (read == null) return; // Transport EOF does not define a keyboard exit binding.
        if (LineEditor.INTERRUPTED.equals(read)) continue;
        String text = read.trim();
        if (text.isEmpty()) continue;
        try {
          var command = resolver.resolve(text, state);
          if (command.launch() == null) {
            if (command.builtin().isEmpty()) continue;
            if (command.builtin().equals("exit")) {
              if (!rootTerminal(sys) || sys.tryCloseTerminal()) return;
              if (confirmShutdown(editor)) {
                sys.requestShutdown();
                return;
              }
            } else if (command.builtin().equals("kill")) {
              var words = command.words();
              long pid;
              try {
                if (words.size() != 2 || !words.get(1).matches("[0-9]+"))
                  throw new NumberFormatException();
                pid = Long.parseLong(words.get(1));
                if (pid <= 0) throw new NumberFormatException();
              } catch (NumberFormatException invalid) {
                throw new ShellException(
                    ShellException.CONFIG_ERROR,
                    "CONFIG_ERROR: Usage: kill <positive PID>; signals such as -9 are not supported");
              }
              boolean accepted = sys.kill(pid);
              out.println("kill: " + pid + (accepted ? " stop request accepted" : " process already ended"));
              out.flush();
            } else if (List.of("cd", "set", "export", "alias").contains(command.builtin())) {
              state.configure(text);
              if ((command.builtin().equals("set") && command.words().size() == 1)
                  || (command.builtin().equals("export")
                      && (command.words().size() == 1
                          || command.words().size() == 2 && command.words().get(1).equals("-p")))) {
                out.print(state.displayVariables(command.builtin().equals("export")));
                out.flush();
              }
            } else if (command.builtin().equals("runat --list")) {
              RuntimeView.display(sys.runtimeList(), state.runtimeId(), out);
            } else {
              throw new ShellException(
                  ShellException.COMMAND_NOT_AVAILABLE, "Command not connected: " + text);
            }
          } else {
            var request = command.launch();
            if (ctx.hostMode() && command.explicitRuntime() && command.isLifecycleTarget()) {
              throw new ShellException(
                  ShellException.CONFIG_ERROR,
                  "CONFIG_ERROR: Explicit runat is not supported for lifecycle target in HostRuntime mode");
            } else if (command.background()) {
              sys.spawn(request);
            } else if (ctx.hostMode() && command.usesHostApplet()) {
              sys.runApplet(request);
            } else if (!ctx.hostMode() && command.usesAppletWorker()) {
              sys.runApplet(request);
            } else {
              long pid = sys.spawn(request);
              var result = sys.waitOutcome(pid);
              if (result.state().equals("FAILED")) {
                String error = result.error();
                String message = result.message();
                err.println("COMMAND_FAILED: " + error + (message.isBlank() ? "" : ": " + message));
                err.flush();
              }
            }
          }
        } catch (Exception failure) {
          Throwable cause = failure;
          while (cause.getCause() != null) cause = cause.getCause();
          if (String.valueOf(cause.getMessage()).contains("SOURCE_CLOSED: caller stopped")) {
            throw failure;
          }
          err.println("COMMAND_FAILED: " + cause.getMessage());
          err.flush();
        }
      }
    } finally {
      if (ownsEditor) {
        editor.close();
      }
    }
  }

  private static void systemConfig(String name, ShellState state) throws IOException {
    String logicalName = "/etc/" + name;
    String source = "META-INF" + logicalName;
    try (InputStream resource = Esh.class.getClassLoader().getResourceAsStream(source)) {
      if (resource != null)
        StartupFiles.execute(
            source, new String(resource.readAllBytes(), StandardCharsets.UTF_8), state::configure);
    } catch (IOException failure) {
      throw new ShellException(
          ShellException.CONFIG_ERROR, source + ": Cannot read configuration", failure);
    }
  }

  private static void userConfig(String name, ShellState state) throws IOException {
    Path path = state.home().resolve(name);
    String text;
    try {
      text = Files.readString(path);
    } catch (NoSuchFileException missing) {
      return;
    } catch (IOException failure) {
      throw new ShellException(
          ShellException.CONFIG_ERROR, path + ": Cannot read configuration", failure);
    }
    StartupFiles.execute(path.toString(), text, state::configure);
  }

  private static boolean rootTerminal(JvkSystem sys) {
    return sys.terminalState().root();
  }

  private static boolean confirmShutdown(LineEditor editor) throws IOException {
    while (true) {
      String read = editor.readLine("Shut down Espressh and stop all running programs? [Y/n] ");
      if (read == null) {
        throw new EOFException("Frontend transport lost during exit confirmation");
      }
      if (LineEditor.INTERRUPTED.equals(read)) {
        return false;
      }
      String answer = read.trim();
      if (answer.isEmpty() || answer.equalsIgnoreCase("y")) return true;
      if (answer.equalsIgnoreCase("n")) return false;
    }
  }
}

package org.espressh.jbox;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.espressh.api.IoBindingDto;
import org.espressh.api.JvkSystem;
import org.espressh.api.PipeDto;
import org.espressh.api.ProcessOutcomeDto;
import org.espressh.api.StreamBindingDto;

/** Managed shell: parsing, pipeline assembly, and shell-local state stay here; execution goes through sys. */
public final class Esh {
  private Esh() {}

  public static void run(String[] args, JBoxContext ctx) throws Exception {
    var sys = ctx.sys();
    var out = ctx.out();
    var err = ctx.err();
    String homeValue = ctx.env().get("HOME");
    Path home = (homeValue == null || homeValue.isBlank()) ? ctx.cwd() : ctx.resolve(homeValue);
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
          var resolved = resolver.resolveLine(text, state);
          if (!resolved.pipeline().isEmpty()) {
            executePipeline(sys, resolved.pipeline(), err);
            continue;
          }
          var command = resolved.single();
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
            } else if (command.builtin().equals("awterm") || command.builtin().equals("xterm")) {
              if (command.words().size() != 1) {
                throw new ShellException(
                    ShellException.CONFIG_ERROR, "CONFIG_ERROR: Usage: " + command.builtin());
              }
              if (ctx.frontendLauncher() == null) {
                throw new ShellException(
                    ShellException.COMMAND_NOT_AVAILABLE,
                    "Frontend launcher is unavailable in this session");
              }
              String summary = ctx.frontendLauncher().open(command.builtin());
              if (summary != null && !summary.isBlank()) {
                out.println(summary);
                out.flush();
              }
            } else {
              throw new ShellException(
                  ShellException.COMMAND_NOT_AVAILABLE, "Command not connected: " + text);
            }
          } else {
            var request = command.launch();
            if (ctx.hostMode()
                && command.explicitRuntime()
                && (command.isLifecycleTarget() || CommandResolver.packagedShell(request, state))) {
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
                reportOutcomeFailure(result, err);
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

  private static void executePipeline(
      JvkSystem sys, List<CommandResolver.PipelineStage> stages, PrintStream err) {
    int n = stages.size();
    long groupId = sys.openForegroundGroup();
    Set<Long> openParentEnds = new LinkedHashSet<>();
    List<Long> spawnedPids = new ArrayList<>(n);
    try {
      try {
        PipeDto[] pipes = new PipeDto[n - 1];
        for (int i = 0; i < n - 1; i++) {
          PipeDto pipe = sys.openPipe();
          pipes[i] = pipe;
          openParentEnds.add(pipe.readEnd());
          openParentEnds.add(pipe.writeEnd());
        }
        for (int i = 0; i < n; i++) {
          var stage = stages.get(i);
          StreamBindingDto stdin =
              (i == 0)
                  ? StreamBindingDto.inherit()
                  : StreamBindingDto.pipe(pipes[i - 1].readEnd());
          StreamBindingDto stdout =
              (i < n - 1)
                  ? StreamBindingDto.pipe(pipes[i].writeEnd())
                  : (stage.stdoutPath() != null
                      ? StreamBindingDto.file(stage.stdoutPath(), stage.stdoutAppend())
                      : StreamBindingDto.inherit());
          StreamBindingDto stderr =
              (i < n - 1 && stage.pipeStderr())
                  ? StreamBindingDto.pipe(pipes[i].writeEnd())
                  : (stage.stderrPath() != null
                      ? StreamBindingDto.file(stage.stderrPath(), stage.stderrAppend())
                      : StreamBindingDto.inherit());
          long pid = sys.spawn(stage.request(), new IoBindingDto(stdin, stdout, stderr), groupId);
          spawnedPids.add(pid);
          if (i > 0) {
            long readEnd = pipes[i - 1].readEnd();
            if (openParentEnds.remove(readEnd)) {
              sys.closeIo(readEnd);
            }
          }
          if (i < n - 1) {
            long writeEnd = pipes[i].writeEnd();
            if (openParentEnds.remove(writeEnd)) {
              sys.closeIo(writeEnd);
            }
          }
        }
      } finally {
        for (long endId : List.copyOf(openParentEnds)) {
          openParentEnds.remove(endId);
          try {
            sys.closeIo(endId);
          } catch (RuntimeException ignored) {
          }
        }
      }

      ProcessOutcomeDto[] outcomes = new ProcessOutcomeDto[spawnedPids.size()];
      for (int i = 0; i < spawnedPids.size(); i++) {
        outcomes[i] = sys.waitOutcome(spawnedPids.get(i));
      }
      ProcessOutcomeDto failureToReport = null;
      if (outcomes.length > 0 && "FAILED".equals(outcomes[outcomes.length - 1].state())) {
        failureToReport = outcomes[outcomes.length - 1];
      } else {
        for (int i = 0; i < outcomes.length - 1; i++) {
          if ("FAILED".equals(outcomes[i].state())) {
            failureToReport = outcomes[i];
            break;
          }
        }
      }
      if (failureToReport != null) {
        reportOutcomeFailure(failureToReport, err);
      }
    } finally {
      sys.closeForegroundGroup(groupId);
    }
  }

  private static void reportOutcomeFailure(ProcessOutcomeDto result, PrintStream err) {
    String error = result.error();
    String message = result.message();
    err.println("COMMAND_FAILED: " + error + (message.isBlank() ? "" : ": " + message));
    err.flush();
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

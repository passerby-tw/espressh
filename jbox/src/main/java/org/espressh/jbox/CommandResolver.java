package org.espressh.jbox;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.espressh.api.LaunchRequestDto;

/** Parsing only. Never loads dispatcher classes in the caller or starts Host executables. */
final class CommandResolver {
    public record Command(String builtin, LaunchRequestDto launch, List<String> words, boolean background,
                          boolean explicitRuntime) {
        public Command { words = List.copyOf(words); }
        public Command(String builtin, LaunchRequestDto launch, List<String> words) {
            this(builtin, launch, words, false, false);
        }
        public Command(String builtin, LaunchRequestDto launch, List<String> words, boolean background) {
            this(builtin, launch, words, background, false);
        }
        int entryIndex() {
            if (launch == null) return -1;
            int index = 0;
            while (index < launch.argv.length) {
                String option = launch.argv[index];
                if (option.startsWith(JAVA_HOME_OPTION)) { index++; continue; }
                if ((option.equals("-cp") || option.equals("-classpath")) && index + 1 < launch.argv.length) {
                    index += 2;
                    continue;
                }
                return index;
            }
            return -1;
        }
        String entry() {
            int idx = entryIndex();
            return idx >= 0 ? launch.argv[idx] : "";
        }
        boolean usesAppletWorker() {
            String entry = entry(); int colon = entry.indexOf(':');
            return !background && !explicitRuntime && colon > 0
                && launch.stdoutPath == null && launch.stderrPath == null
                && !LIFECYCLE_TARGETS.contains(entry.substring(colon + 1));
        }
        boolean isLifecycleTarget() {
            String entry = entry(); int colon = entry.indexOf(':');
            return colon > 0 && LIFECYCLE_TARGETS.contains(entry.substring(colon + 1));
        }
        boolean usesHostApplet() {
            String entry = entry(); int colon = entry.indexOf(':');
            return !background && !explicitRuntime && colon > 0
                && !LIFECYCLE_TARGETS.contains(entry.substring(colon + 1));
        }
    }

    public record PipelineStage(
            LaunchRequestDto request,
            String stdoutPath,
            boolean stdoutAppend,
            String stderrPath,
            boolean stderrAppend,
            boolean pipeStderr) {}

    public record ResolvedLine(Command single, List<PipelineStage> pipeline) {
        public ResolvedLine { pipeline = List.copyOf(pipeline); }
    }

    private static final String JAVA_HOME_OPTION = "--java.JavaHome=";
    private static final Set<String> BUILTINS = Set.of("cd", "set", "export", "alias", "exit", "kill");
    private static final Set<String> LIFECYCLE_TARGETS = Set.of("esh", "init", "shutdown");

    public Command resolve(String line, ShellState shell) {
        var invocation = ShellWords.invocation(line);
        return resolveSingleStage(
            new ShellWords.StageInvocation(invocation.words(), invocation.stdout(), invocation.stderr(), false),
            invocation.background(),
            shell);
    }

    public ResolvedLine resolveLine(String line, ShellState shell) {
        var parsed = ShellWords.pipeline(line);
        var stages = parsed.stages();
        if (stages.isEmpty()) {
            return new ResolvedLine(new Command("", null, List.of()), List.of());
        }
        if (stages.size() == 1) {
            return new ResolvedLine(resolveSingleStage(stages.get(0), parsed.background(), shell), List.of());
        }
        int n = stages.size();
        List<PipelineStage> resolvedStages = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            var stage = stages.get(i);
            var command = resolveWords(stage.words(), shell);
            if (command.launch() == null) {
                String name = command.builtin().isEmpty() ? stage.words().get(0) : command.builtin();
                throw config("Shell builtin cannot be used in a pipeline: " + name);
            }
            if (command.isLifecycleTarget() || packagedShell(command.launch(), shell)) {
                throw config("Terminal lifecycle target cannot be used in a pipeline");
            }
            if (isInteractiveTop(command)) {
                throw config("Interactive top cannot be used in a pipeline; use 'top -b -n 1'");
            }
            if (i < n - 1 && stage.stdout() != null) {
                throw config("Output redirection (>) is only allowed on the final pipeline stage");
            }
            if (i < n - 1 && stage.pipeStderr() && stage.stderr() != null) {
                throw config("Cannot combine stderr redirection (2>) with |&");
            }
            LaunchRequestDto cleanLaunch =
                command.explicitRuntime()
                    ? splitExplicitTarget(command)
                    : command.launch();
            String outPath = stage.stdout() != null ? redirectPath(stage.stdout(), cleanLaunch.cwd) : null;
            boolean outAppend = stage.stdout() != null && stage.stdout().append();
            String errPath = stage.stderr() != null ? redirectPath(stage.stderr(), cleanLaunch.cwd) : null;
            boolean errAppend = stage.stderr() != null && stage.stderr().append();
            resolvedStages.add(
                new PipelineStage(cleanLaunch, outPath, outAppend, errPath, errAppend, stage.pipeStderr()));
        }
        return new ResolvedLine(null, resolvedStages);
    }

    private Command resolveSingleStage(ShellWords.StageInvocation invocation, boolean background, ShellState shell) {
        var command = resolveWords(invocation.words(), shell);
        if (background && command.launch() == null) throw unavailable("Builtin cannot run in background");
        var launch = command.launch();
        if (invocation.redirected()) {
            if (launch == null) throw unavailable("Builtin output redirection is not supported");
            launch = new LaunchRequestDto(
                launch.runtimeId, launch.argv, launch.cwd, launch.environmentKeys, launch.environmentValues,
                launch.classpath, redirectPath(invocation.stdout(), launch.cwd),
                invocation.stdout() != null && invocation.stdout().append(),
                redirectPath(invocation.stderr(), launch.cwd),
                invocation.stderr() != null && invocation.stderr().append());
        }
        var resolved = new Command(command.builtin(), launch, command.words(), background, command.explicitRuntime());
        String entry = resolved.entry();
        int colon = entry.indexOf(':');
        boolean shellJar = (invocation.redirected() || resolved.background() || resolved.explicitRuntime())
            && packagedShell(launch, shell);
        if (invocation.redirected()
            && (shellJar || colon > 0 && LIFECYCLE_TARGETS.contains(entry.substring(colon + 1)))) {
            throw unavailable("Terminal lifecycle targets do not support output redirection");
        }
        if (resolved.background() && (shellJar || colon > 0 && entry.substring(colon + 1).equals("esh"))) {
            throw unavailable("Nested esh requires terminal input; background nested esh is not supported");
        }
        if (resolved.explicitRuntime() && !resolved.isLifecycleTarget() && !shellJar && resolved.launch() != null) {
            LaunchRequestDto normalized = splitExplicitTarget(resolved);
            if (normalized != resolved.launch()) {
                resolved = new Command(
                    resolved.builtin(), normalized, resolved.words(), resolved.background(), true);
            }
        }
        return resolved;
    }

    private static LaunchRequestDto splitExplicitTarget(Command command) {
        LaunchRequestDto launch = command.launch();
        if (launch == null) return null;
        int idx = command.entryIndex();
        if (idx < 0) return launch;
        String entry = launch.argv[idx];
        int colon = entry.indexOf(':');
        if (colon <= 0) return launch;
        String className = entry.substring(0, colon);
        String target = entry.substring(colon + 1);
        if (LIFECYCLE_TARGETS.contains(target)) return launch;
        String[] nextArgv = new String[launch.argv.length + 1];
        System.arraycopy(launch.argv, 0, nextArgv, 0, idx);
        nextArgv[idx] = className;
        nextArgv[idx + 1] = target;
        System.arraycopy(launch.argv, idx + 1, nextArgv, idx + 2, launch.argv.length - (idx + 1));
        return new LaunchRequestDto(
            launch.runtimeId,
            nextArgv,
            launch.cwd,
            launch.environmentKeys,
            launch.environmentValues,
            launch.classpath,
            launch.stdoutPath,
            launch.stdoutAppend,
            launch.stderrPath,
            launch.stderrAppend);
    }

    private static boolean isInteractiveTop(Command command) {
        LaunchRequestDto launch = command.launch();
        if (launch == null) return false;
        int idx = command.entryIndex();
        if (idx < 0) return false;
        String entry = launch.argv[idx];
        List<String> tail;
        int colon = entry.indexOf(':');
        if (colon > 0) {
            if (!"top".equals(entry.substring(colon + 1))) return false;
            tail = List.of(launch.argv).subList(idx + 1, launch.argv.length);
        } else if ("org.espressh.jbox.JBox".equals(entry) && idx + 1 < launch.argv.length) {
            if (!"top".equals(launch.argv[idx + 1])) return false;
            tail = List.of(launch.argv).subList(idx + 2, launch.argv.length);
        } else {
            return false;
        }
        return !tail.equals(List.of("-b", "-n", "1"));
    }

    static boolean packagedShell(LaunchRequestDto launch, ShellState shell) {
        if (launch == null) return false;
        int index = 0;
        while (index < launch.argv.length) {
            String option = launch.argv[index];
            if (option.startsWith(JAVA_HOME_OPTION)) { index++; continue; }
            if ((option.equals("-cp") || option.equals("-classpath")) && index + 1 < launch.argv.length) {
                index += 2;
                continue;
            }
            break;
        }
        if (index + 1 >= launch.argv.length || !launch.argv[index].equals("-jar")) return false;
        try {
            Path jar = Path.of(launch.cwd).resolve(launch.argv[index + 1]);
            boolean current = false;
            for (Path entry : shell.classpath()) {
                if (java.nio.file.Files.isSameFile(jar, entry)) { current = true; break; }
            }
            Path distribution = shell.distribution();
            if (!current && distribution != null) {
                current = java.nio.file.Files.isSameFile(jar, distribution);
            }
            if (!current) return false;
            try (var file = new java.util.jar.JarFile(jar.toFile())) {
                var manifest = file.getManifest();
                return manifest != null
                    && "org.espressh.runtime.Espressh".equals(manifest.getMainAttributes().getValue("Main-Class"))
                    && file.getJarEntry("org/espressh/jbox/JBox.class") != null;
            }
        } catch (java.io.IOException | java.nio.file.InvalidPathException unavailable) {
            // Entry failures are reported by the normal managed launch path.
            return false;
        }
    }

    private Command resolveWords(List<String> words, ShellState shell) {
        List<String> w = new ArrayList<>(words);
        if (w.isEmpty()) return new Command("", null, w);
        List<String> expansion = shell.aliases().get(w.get(0));
        if (expansion != null) { w.remove(0); w.addAll(0, expansion); }
        // Recursive alias semantics are deferred; a second expansion is not guessed.
        if (shell.aliases().containsKey(w.get(0)) && expansion != null) {
            throw new ShellException(ShellException.COMMAND_NOT_AVAILABLE, "Recursive/chained alias is not supported");
        }
        if (BUILTINS.contains(w.get(0))) return new Command(w.get(0), null, w);
        String runtime = shell.runtimeId();
        boolean explicitRuntime = false;
        if (w.get(0).equals("runat")) {
            if (w.size() == 2 && w.get(1).equals("--list")) return new Command("runat --list", null, w);
            if (w.size() < 3) throw unavailable("runat requires runtime and command");
            runtime = w.remove(1); w.remove(0);
            explicitRuntime = true;
            boolean javaForm = w.get(0).equals("java");
            if (javaForm) w.remove(0);
            if (w.isEmpty()) throw unavailable("Missing Java entry");
            rejectJavaHomeWithRunat(w);
            // Preserve the existing provider-owned grammar when java is omitted.
            if (!javaForm) {
                expandLauncher(w, shell);
                return managed(runtime, w, shell, shell.classpath(), true, null);
            }
            w.add(0, "java");
        }
        if (Set.of("javac", "javap", "jar", "javadoc").contains(w.get(0))) {
            return managed(runtime, w, shell, shell.classpath(), explicitRuntime, null);
        }
        boolean javaForm = w.get(0).equals("java");
        if (javaForm) w.remove(0);
        if (w.isEmpty()) throw unavailable("Missing Java entry");
        List<Path> cp = shell.classpath(); String javaHome = null; boolean explicitClasspath = false;
        while (!w.isEmpty()) {
            String option = w.get(0);
            if (javaForm && (option.startsWith(JAVA_HOME_OPTION) || option.equals("--java.JavaHome"))) {
                if (!option.startsWith(JAVA_HOME_OPTION) || option.length() == JAVA_HOME_OPTION.length()) {
                    throw config("JavaHome requires --java.JavaHome=<non-empty path>");
                }
                if (javaHome != null) throw config("Duplicate JavaHome option");
                javaHome = w.remove(0);
            } else if (option.equals("-cp") || option.equals("-classpath")) {
                if (explicitClasspath) throw unavailable("Duplicate classpath option");
                if (w.size() < 3) throw unavailable("Missing classpath or entry");
                String value = w.remove(1); w.remove(0); cp = new ArrayList<>(); explicitClasspath = true;
                for (String p : value.split(java.util.regex.Pattern.quote(File.pathSeparator), -1)) {
                    cp.add(shell.cwd().resolve(p.isEmpty() ? "." : p).normalize());
                }
            } else break;
        }
        if (w.isEmpty()) throw unavailable("Missing Java entry");
        if (javaForm && w.get(0).equals("-version")) {
            if (w.size() != 1) throw config("-version does not accept an application entry or arguments");
            return managed(runtime, w, shell, List.of(), explicitRuntime, javaHome);
        }
        if (w.get(0).startsWith("-") && !w.get(0).equals("-jar")) {
            throw config("Unsupported managed Java option: " + w.get(0));
        }
        if (w.get(0).endsWith(".jar")) w.add(0, "-jar");
        if (w.get(0).equals("-jar")) {
            if (w.size() < 2) throw unavailable("Missing JAR path");
            w.set(1, shell.cwd().resolve(w.get(1)).normalize().toString());
            return managed(runtime, w, shell, List.of(), explicitRuntime, javaHome);
        }
        expandLauncher(w, shell);
        boolean classMain = javaForm && w.get(0).matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*");
        if (!classMain && !w.get(0).matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*:[A-Za-z_][A-Za-z0-9_-]*")) {
            throw unavailable("No managed command: " + w.get(0));
        }
        return managed(runtime, w, shell, cp, explicitRuntime, javaHome);
    }

    private static void rejectJavaHomeWithRunat(List<String> w) {
        int index = 0;
        while (index < w.size()) {
            String option = w.get(index);
            if (option.startsWith(JAVA_HOME_OPTION) || option.equals("--java.JavaHome")) {
                throw config("runat and JavaHome cannot select a runtime in the same invocation");
            }
            if ((option.equals("-cp") || option.equals("-classpath")) && index + 1 < w.size()) {
                index += 2;
                continue;
            }
            return;
        }
    }

    private static void expandLauncher(List<String> w, ShellState shell) {
        int colon = w.get(0).indexOf(':');
        if (colon < 1) return;
        String name = w.get(0).substring(0, colon);
        List<String> a = shell.aliases().get(name);
        if (a == null) return;
        if (a.size() != 1 || a.get(0).contains(":")) throw unavailable("Launcher alias must name one class");
        w.set(0, a.get(0) + w.get(0).substring(colon));
    }

    private static Command managed(String runtime, List<String> w, ShellState s, List<Path> cp,
                                   boolean explicitRuntime, String javaHome) {
        if (javaHome != null) w.add(0, javaHome);
        return new Command(null, LaunchRequests.create(runtime, w, s.cwd(), s.environment(), cp), w, false,
            explicitRuntime || javaHome != null);
    }

    private static String redirectPath(ShellWords.Redirection redirection, String cwd) {
        if (redirection == null) return null;
        try { return Path.of(cwd).resolve(redirection.path()).normalize().toString(); }
        catch (java.nio.file.InvalidPathException invalid) { throw config("Invalid redirection path: " + invalid.getReason()); }
    }

    private static ShellException config(String message) {
        return new ShellException(ShellException.CONFIG_ERROR, ShellException.CONFIG_ERROR + ": " + message);
    }

    private static ShellException unavailable(String message) {
        return new ShellException(ShellException.COMMAND_NOT_AVAILABLE, message);
    }
}

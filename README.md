# Espressh

A shell for Espresso. Background articles: [Run multiple Java applications in a single JVM](https://bgplayground.blogspot.com/2026/11/run-multiple-java-applications-in.html) and [HostRuntime: A Bilateral Contract for Running Java Programs in One JVM](https://bgplayground.blogspot.com/2026/12/hostruntime-bilateral-contract-for.html).

<p align="left">
  <img src="https://github.com/user-attachments/assets/8e19fe51-0822-4998-9f1a-f164b174db4a"
       alt="espressh"
       width="240">
</p>

Espressh uses GraalVM Espresso to run Java applications and provides an interactive `esh` shell, managed processes, virtual terminals, and basic command utilities. JVK coordinates application startup, input and output, interruption, and shutdown within one host JVM.

**Run existing Java applications without changing their source, recompiling them, or adding a JVK API dependency.** Compatibility depends on the selected guest JDK and the Java APIs supported by Espresso.

The `espressh-leyden` branch supports optional Leyden AOT caching for Host startup. Guest standard output and error use direct Espresso interop for flush, with stream bytes carried by EspressoLibs.

`master` focuses on the Java-only Espressh runtime (`HostRuntime` + Espresso). If you need a Polyglot shell and multi-language runtimes (such as GraalJS or GraalWasm), see [TruffleShell](https://github.com/passerby-tw/TruffleShell). The earlier multi-language branches remain available as `espressh-js` and `espressh-python`.

## How it works

- **JVK** manages processes, virtual terminals, and resource lifecycles.
- **JVP** is a managed logical process identified by a PID within Espressh. Guest-backed JVPs run inside their own Espresso Context; when boot-time `HostRuntime` is enabled, built-in JBox targets run as Host-backed JVPs without a Polyglot Context.
- **VTS** provides virtual terminals and manages frontend connections and foreground input.
- **JBox** supplies `init`, `esh`, and built-in command utilities (`org.espressh.jbox.coreutils` and process views).

Java applications run in separate Espresso Guest JVPs. In the default Guest mode, short JBox commands run sequentially in a persistent worker JVP owned by the shell to reduce Context startup overhead; in boot-time `HostRuntime` mode, built-in JBox targets run directly as managed Host-backed JVPs while Espresso initialization is deferred until a Java application, JDK tool, or explicit `runat` Guest command is executed.

## Requirements

The build and runtime have been verified with:

| Component | Environment |
| --- | --- |
| Operating system | Linux x86_64 |
| Host JDK | GraalVM Community 25.6.5.1 (JDK 25.0.5.1) |
| Maven | 3.8.7 |
| Maven SDK (Espresso, Truffle, and Polyglot) | 25.6.5.1 |

Use a complete JDK and check which Java installation Maven uses:

```sh
java -version
mvn -version
```

The [root POM](pom.xml) pins the SDK version through `graalvm.version` and sets the Java compilation target through `maven.compiler.release` (17). Build and run the complete distribution with the JDK 25 environment above.

## Build

From the repository root:

```sh
mvn clean package
```

The first build needs network access to download Maven dependencies. Maven writes the main executable JAR to `runtime/target/espressh.jar` and copies unmodified third-party and optional module JARs into the adjacent `runtime/target/lib/` directory.

`espressh.jar` packages only Espressh's core modules (`jvk-api`, `core`, `guest-bootstrap`, `jbox`, and `runtime`) and references `lib/*.jar` through its Manifest `Class-Path`. Deploy `espressh.jar` and its adjacent `lib/` directory together. **A JDK must still be installed.**

The [guest-bootstrap POM](guest-bootstrap/pom.xml) extracts the Guest Polyglot API from the pinned Espresso SDK for compilation. At runtime Espresso provides that API to each Guest Context. The [runtime POM](runtime/pom.xml) assembles `espressh.jar` and `lib/`.

When a Guest Context is needed, Espressh prepares a small private Guest classpath in the host JVM's temporary directory, which must be writable, and removes the temporary files after confirmed shutdown.

Stop any Espressh instance using the JAR before rebuilding it, or build in a separate directory to avoid replacing a running application's JAR.

## Start the shell

From the repository root:

```sh
java -jar runtime/target/espressh.jar
```

Startup creates JVK, runs `init`, and opens `esh` on the host console:

```text
esh> pwd
esh> ls
esh> echo hello
hello
esh> java -version
```

You can also copy `espressh.jar` together with its adjacent `lib/` directory to another location and start it there:

```sh
java -jar espressh.jar
```

### Boot-time HostRuntime and line editor selection

By default, `java -jar runtime/target/espressh.jar` runs `init` and `esh` inside Espresso Guest Contexts.

To run built-in JBox (`init`, `esh`, and built-in commands) on `HostRuntime` and defer Espresso Engine initialization until the first Java application or Guest command:

```sh
java -Despressh.hostruntime=true -jar runtime/target/espressh.jar
# Or boot directly into esh as PID 1:
java -Despressh.hostruntime=true -jar runtime/target/espressh.jar jbox:esh
```

`HostRuntime` is activated **only at boot time** when all three conditions hold:

1. `-Despressh.hostruntime=true` is set on the host JVM.
2. The boot entry is the built-in `org.espressh.jbox.JBox` targeting `init` or `esh`.
3. The selected boot artifact matches the running `espressh.jar` (external `--boot` JARs run on the Guest path).

After boot, user applications and explicit `runat` commands run in Espresso Guest JVPs; explicit `runat` targeting lifecycle entries (`esh`, `init`, `shutdown`) in `HostRuntime` mode is rejected with `CONFIG_ERROR`.

Built-in `org.espressh.jbox.coreutils` utilities follow a pure-JDK bilateral contract defined in `org.espressh.jbox.spi` (`IoContext`, `FsContext`, and `Applet`), with zero `jvk-api` or third-party dependencies (`java.base` only). `jbox.spi` and `jbox.coreutils` can be compiled and embedded standalone on JDK 17+, and are checked by both the Ring 0 static bytecode gate (`Ring0StaticValidationTest`) and the shared `AppletContractTest` TCK.

In `HostRuntime` mode, `esh` selects a `LineEditor` at boot through `LineEditorProvider`:

- **Optional JLine line editor (`jvk-mod-jline`)**: Loaded automatically from `lib/jvk-mod-jline-*.jar` (using pure-Java `jline-terminal` and `jline-reader` only, excluding `jline-native` and `jline-builtins`), providing in-memory command history and line editing with strict single-line foreground handoff.
- **Built-in fallback (`ShellLineEditor`) and JLine-less distribution**: Used automatically when `-Despressh.lineeditor=none` (or `shell`) is passed at startup, or when `lib/jvk-mod-jline-*.jar` (and `lib/jline-*.jar`) are removed from `lib/`. All built-in `jbox` utilities are zero-dependency pure Java NIO and run identically without any JLine JAR present.

### Optional Terminal Frontends (`AWTerm` Sidecar & `xterm` Web)

Espressh Core stays headless (`-Djava.awt.headless=true`) with zero UI/AWT/Kotlin dependencies in `espressh.jar` or `lib/`. Optional terminal frontends can be started either at boot via `-Despressh.frontend` (supports an explicit comma-separated fallback order such as `awterm,xterm`) or interactively from `esh>` via the built-in `awterm` and `xterm` commands (delegated through JVK's shell-only Host bridge; ordinary JVPs never gain OS process or socket capabilities):

- **`awterm` (Host Mode Sidecar)**: Lazily launches a single out-of-process `AWTerm` JVM to multiplex N windows over `127.0.0.1:0` authenticated by a one-time 32-byte token sent strictly via child `stdin`. Stage `runtime/target/share/awterm/` at build time either from JitPack with `mvn clean package -Pawterm` (override coordinates via `-Dawterm.version=<tag>`) or from a local AWTerm build with `mvn clean package -Dawterm.dist.dir=../awterm/target`, or assemble post-build with `scripts/assemble-desktop.sh <espressh-repo> <awterm-repo> <output-dir>` (defaults to `share/awterm/`, with `AWTerm/` legacy fallback, or override via `-Despressh.frontend.awterm.dir=<path>`). If absent, Host Console remains available and `FRONTEND_UNAVAILABLE` is reported.
- **`xterm` (Local Web Frontend)** opens the system default browser on the first request (Linux desktop with `/usr/bin/gio`, macOS with `/usr/bin/open`). Host and Guest shells share the same terminal page. Enter the one-time Host Console pairing code once for the first tab; while the browser page remains connected, subsequent `xterm` requests (and any requests queued before the first pairing completes) automatically open new tabs in that page using the paired session cookie without re-entering a pairing code (each tab still requires an `esh`-authorized single-use WebSocket ticket). Once all terminals disconnect, the session cookie is revoked and the next request opens the browser and requires a fresh pairing code. Codes expire after two minutes, with up to 64 pending.

The browser controls its address bar. A missing launcher or a rejected launch fails the command. If the desktop accepts the launch but no window appears, open the printed `XTERM_URL` manually. Use `-Despressh.frontend.browser=manual` for manual opening or `-Despressh.frontend.browser=/absolute/path/to/chromium` for Chromium app mode.

The web server listens on an ephemeral port at `127.0.0.1` and checks the request host and origin. A wrong guess counts toward the five-attempt limit for each pending code it was checked against. Opening another window does not reset that limit. Pairing sets an `HttpOnly`, `SameSite=Strict` cookie. Each tab needs a single-use WebSocket ticket before it can allocate a VT.

Maven downloads the browser assets into `${settings.localRepository}/espressh/web` and verifies their SHA-256 checksums before bundling them in `espressh.jar`. To skip all browser asset downloads in either online or offline builds, supply `-Dxterm.assets.dir=/path/to/vendor` with [all four files](runtime/src/main/resources/META-INF/espressh/web/vendor/README.md). Runtime use requires no CDN or npm.

```sh
# Example: headless Core + interactive esh> awterm / xterm commands
java -Djava.awt.headless=true -Despressh.hostruntime=true -jar espressh.jar

# Example: open frontend automatically at boot
java -Djava.awt.headless=true -Despressh.hostruntime=true -Despressh.frontend=xterm -jar runtime/target/espressh.jar
java -Djava.awt.headless=true -Despressh.hostruntime=true -Despressh.frontend=awterm -Despressh.frontend.windows=2 -jar espressh.jar
```

### Optional Host startup cache

Use the Host JDK's Leyden AOT cache to reuse class linking and method profiles from a training run. Run the commands below in the Host shell, from the repository root. During training, run representative commands and Java applications in `esh`, then enter `exit` and confirm shutdown so the JVM can write the cache.

```sh
java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTCacheOutput=runtime/target/espressh.aot \
  -jar runtime/target/espressh.jar
```

Start Espressh with the resulting cache.

```sh
java --add-modules=jdk.internal.vm.ci -Xmx3g \
  -XX:AOTMode=on -XX:AOTCache=runtime/target/espressh.aot -Xlog:aot \
  -jar runtime/target/espressh.jar
```

Check the startup log for `Using AOT-linked classes: true`. Keep `--add-modules=jdk.internal.vm.ci` in both commands for the GraalVM build listed above. Use the same Host JDK build, JAR, and JVM settings for both runs. Train again after rebuilding the JAR or upgrading the Host JDK. Each new Guest still initializes its own Espresso Context.

## Docker

The [Dockerfile](Dockerfile) uses `ghcr.io/graalvm/jdk-community:25i5-25.0.5.0.3-ol9` for both stages through `GRAALVM_IMAGE`. The build stage runs `mvn -B -ntp package`. The final image contains the complete JDK and starts `/opt/espressh/espressh.jar` with `java -jar`.

Build the image from the repository root:

```sh
docker build -t espressh .
```

Start an interactive session:

```sh
docker run --rm -it --init espressh
```

To access applications and files from the current host directory:

```sh
docker run --rm -it --init \
  --mount "type=bind,source=$(pwd),target=/workspace" \
  espressh
```

The container starts `esh` in `/workspace`. It runs as the `espressh` user with UID 1000; mounted files need appropriate read/write permissions for that user. Use `exit` and confirm shutdown to end the session.

To use Leyden in the container, train with the same image you will run and store the cache under a writable bind mount such as `/workspace`. Override the entrypoint with `--entrypoint java` and pass the training or startup flags before `-jar /opt/espressh/espressh.jar`. Use the same container cache path in both runs.

This image provides the CLI. GUI display forwarding is not configured. Use `-it` for an interactive terminal. Piped stdin reaches EOF after its queued bytes are read.

## Run Java applications

Enter an executable JAR's path directly:

```text
esh> /path/to/application.jar
```

Or use the explicit `java` launcher syntax:

```text
esh> java /path/to/application.jar
esh> java -jar /path/to/application.jar
esh> java -cp /path/to/classes com.example.Main
```

`java` is a **launcher keyword** recognized by `esh`. Espressh parses the launch arguments and asks JVK to execute the application in an Espresso JVP. All three JAR forms use the same managed launch mechanism; when `-jar` is omitted, the `.jar` extension identifies the entry as a JAR. Use `java` with a fully qualified class name to launch a class main method.

Relative paths resolve against the shell's working directory, which you can change with `cd`. File operations use the host filesystem with the current OS user's permissions.

### Select a guest JDK

The default guest JDK comes from the running host JVM's actual `java.home`. To select another compatible, complete JDK for one invocation:

```text
esh> java --java.JavaHome=/path/to/jdk -version
esh> java --java.JavaHome=/path/to/jdk -jar /path/to/application.jar
```

This selects the new process's guest JDK. It does not change the host JVM, the Espresso implementation, or the current shell's runtime.

## Use JDK tools directly

Espressh integrates `javac`, `javap`, `jar`, and `javadoc`. Enter their names directly in `esh`; each tool runs in a managed JVP through the selected guest JDK's `java.util.spi.ToolProvider`.

For example, with a `Hello.java` file containing a main method in the working directory:

```text
esh> javac -d out Hello.java
esh> java -cp out Hello
esh> javap -classpath out Hello
esh> jar --create --file hello.jar --main-class Hello -C out .
esh> hello.jar
esh> javadoc -d api Hello.java
```

The guest JDK's tool implementation handles tool arguments. Support depends on that JDK and Espresso compatibility:

- The selected guest JDK must include the tool and its ToolProvider. Otherwise, the tool is reported as unavailable.
- JVM options handled by standalone tool launchers, such as `-J...`, are unsupported. They do not configure the host JVM or guest Context.
- Only the four tools above are integrated. Commands such as `jps`, `jcmd`, and `jlink` are not integrated.
- Annotation processors, compiler plugins, and doclets run in the guest with the same API and permission limits. Features requiring unsupported native APIs or host process creation cannot be used.

## One JAR, two entry points

Running `java -jar espressh.jar` on the host JVM starts JVK. Running the same JAR inside Espressh starts a nested `esh`:

```text
esh> java runtime/target/espressh.jar
esh> exit
esh>
```

This example assumes startup from the repository root. If you started a copied `espressh.jar`, use `java espressh.jar` instead.

The nested entry must reference the **same physical JAR** used to start the current instance. It accepts no additional application arguments, background execution, or redirection. You can also enter `esh` directly to start a nested shell. Its `exit` command returns to the parent shell.

Unread input stays in the terminal queue when the foreground changes. Each `esh` reads one command line at a time, so a nested shell can read the remaining lines from the same input stream.

## Commands

| Command | Purpose |
| --- | --- |
| `pwd`, `cd <directory>` | Show or change the working directory |
| `ls`, `ls -l`, `ls -t` | List files |
| `cat [file ...]` | Print file or standard input contents |
| `mkdir`, `touch`, `rm`, `cp`, `mv`, `stat` | Pure-Java NIO file and directory utilities (`HostRuntime` and Guest modes) |
| `wc`, `head`, `tail`, `sort`, `grep`, `cut`, `uniq` | Pure-Java NIO text and stream utilities (`HostRuntime` and Guest modes) |
| `date`, `sleep` | Time display (`java.time`) and cooperatively interruptible sleep (`HostRuntime` and Guest modes) |
| `ps` | List currently active managed processes |
| `top` | Refresh the process view every two seconds; enter `q` followed by Enter to leave |
| `top -b -n 1` | Print one process snapshot |
| `kill <PID>` | Stop a managed process |
| `runat --list` | List available guest runtime selections |
| `awterm`, `xterm` | Open an `AWTerm` sidecar window or local `xterm` web terminal via JVK's Host frontend bridge |
| `exit` | Leave the current shell |
| `shutdown` | Request coordinated shutdown of Espressh and all managed programs |

### Pipelines, background execution, and output redirection

Connect two or more commands into a foreground pipeline with `|` (stdout to next stage's stdin) or `|&` (both stdout and stderr to next stage's stdin):

```text
esh> ls -l | grep "\.jar" | wc -l
esh> cat app.log | sort | uniq -c > summary.txt
esh> java -cp out App |& head -n 20
```

JVK provides caller-scoped bounded 64 KiB `BytePipe` handles (`openPipe`, `IoBindingDto`, and terminal foreground groups) while `esh` assembles pipelines in userland. Pipelines work identically in `HostRuntime` and Guest modes, including mixed Host↔Guest pipelines (`HostRuntime` built-ins stay on Host with zero Espresso initialization when all stages are built-ins). Shell builtins, terminal lifecycle targets (`init`, `esh`, `shutdown`), interactive `top` (use `top -b -n 1`), non-final stdout redirection (`>`), and background pipelines (`| ... &`) are rejected with `CONFIG_ERROR`.

Run a single application in the background with `&`:

```text
esh> java -jar /path/to/application.jar &
esh> ps
```

Background processes retain the original terminal's stdout and stderr but do not acquire terminal stdin or foreground ownership. Reads from stdin return EOF. Use `ps` to find a PID, then `kill <PID>` to stop it.

Redirect output with:

```text
esh> java -jar /path/to/application.jar > output.txt 2> error.txt
esh> echo hello >> output.txt
```

Supported operators are `>`, `1>`, and `>>` for stdout, and `2>` and `2>>` for stderr. Shell builtins and lifecycle commands do not support redirection. Host engine logs are independent of guest stderr redirection.

## Exit and shutdown

In a nested shell, `exit` ends that shell and returns to its parent.

In the host console's root shell, `exit` asks:

```text
Shut down Espressh and stop all running programs? [Y/n]
```

Enter `Y` or press Enter to coordinate shutdown of all JVPs and exit Espressh. Enter `N` to keep the current shell running. The `shutdown` command submits a system-wide shutdown request directly.

## Current limitations

- Espressh uses EspressoLibs in no-native mode. Some Java native APIs are not yet supported, and guests cannot create host processes.
- The verified configuration above covers the command-line runtime (including the Console TTY and file operation adapters aligned with Espresso `25.6.5.1` / Guest JDK `25.0.5.1`). The version-gated AWT and Unix identity adapters still require their original Espresso `25.4.4.1.1` and Guest JDK `25.0.4.1.1` combination.
- There is no host shell or native command fallback. `esh` does not implement Bash compatibility.
- Stdin redirection (`<`), `2>&1`, background pipelines (`| ... &`), `jobs` / `fg` / `bg`, `kill -9`, and arbitrary JVM options are unsupported.
- JVPs share the host JVM's heap and GC. Per-JVP CPU and memory usage is currently unavailable. Espressh does not provide hard resource isolation or a security sandbox for untrusted code.
- Compatibility with other platforms and JDK combinations has not been fully verified.

## Source layout

| Module | Contents |
| --- | --- |
| [jvk-api](jvk-api/) | Public Java API and VTS interfaces for applications |
| [core](core/) | Processes, VTS, runtime policy, and lifecycle management |
| [guest-bootstrap](guest-bootstrap/) | Guest API provider, IO, and AWT adapters |
| [jbox](jbox/) | Zero-dependency `jbox.spi` (`IoContext`, `FsContext`, `Applet`), `jbox.coreutils`, shared `AppletContractTest` TCK, `init`, `esh`, `LineEditor` SPI, and isolated `jbox.guest` adapter |
| [jvk-mod-jline](jvk-mod-jline/) | Optional pure-Java JLine `LineEditorProvider` module deployed in `lib/` |
| [runtime](runtime/) | Host entry point, `HostRuntime`, Espresso integration, and `espressh.jar` + `lib/` packaging |

Only applications that explicitly use JVK features, such as requesting a VTS virtual terminal, need `jvk-api`. Ordinary Java applications have no such dependency. Use Maven `provided` scope when depending on the API. Espressh supplies the API and provider at runtime; applications should not bundle JVK or Espresso implementations.

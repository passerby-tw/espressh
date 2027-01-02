package org.espressh.runtime;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.JarFile;
import org.espressh.core.*;

/** Host executable entry. Guest init is always executed by the pinned Espresso provider. */
public final class HostLauncher {
    private HostLauncher() {}
    public record Prepared(BootPlan boot,Path hostJavaHome,String entryClass) {}
    public static Prepared prepare(Path runningArtifact,List<String> argv,Path cwd,Map<String,String> env) throws IOException {
        boolean packaged=false;
        if(Files.isRegularFile(runningArtifact))try(var jar=new JarFile(runningArtifact.toFile())) {
            packaged=jar.getJarEntry("org/espressh/jbox/JBox.class")!=null;
        }
        BootPlan boot=argv.size()>0&&argv.get(0).equals("--boot")?BootPlan.split(argv,cwd,env):
            packaged?BootPlan.packaged(runningArtifact,argv,cwd,env):BootPlan.split(argv,cwd,env);
        String entry=boot.launcher().equals("jbox")?"org.espressh.jbox.JBox":boot.launcher();
        if(!entry.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*"))
            throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,"Invalid managed launcher class");
        try(var jar=new JarFile(boot.artifact().toFile())) {
            if(jar.getJarEntry(entry.replace('.','/')+".class")==null)
                throw new KernelException(ErrorCode.ENTRY_NOT_FOUND,"Initial launcher is absent from selected boot artifact: "+boot.launcher());
        }
        Path home=Path.of(System.getProperty("java.home")).toRealPath();
        validateHome(home);
        return new Prepared(boot,home,entry);
    }
    private static void validateHome(Path home) {
        if(!Files.isRegularFile(home.resolve("release"))||!Files.isRegularFile(home.resolve("lib/modules")))
            throw new KernelException(ErrorCode.START_FAILED,"Host java.home is not a complete supported modular JDK: "+home);
    }
    private static final Map<String, String> AUDITED_LINE_EDITORS =
        Map.of("jline", "org.espressh.jline.JlineLineEditorProvider");
    private static final String LINE_EDITOR_SERVICE =
        "META-INF/services/" + org.espressh.jbox.LineEditorProvider.class.getName();

    static org.espressh.jbox.LineEditorProvider discoverLineEditorProvider(
        String selection, Path trustedBootstrap) {
        return discoverLineEditorProvider(
            selection, HostLauncher.class.getClassLoader(), trustedBootstrap);
    }

    static org.espressh.jbox.LineEditorProvider discoverLineEditorProvider(
        String selection, ClassLoader loader, Path trustedBootstrap) {
        String mode = selection == null ? "" : selection.trim();
        if (mode.equalsIgnoreCase("none")
            || mode.equalsIgnoreCase("shell")
            || mode.equalsIgnoreCase("basic")) {
            return null;
        }
        if (!mode.isEmpty() && !AUDITED_LINE_EDITORS.containsKey(mode)) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR, "Unsupported line editor provider: " + mode);
        }
        if (loader == null || trustedBootstrap == null) {
            if (!mode.isEmpty()) {
                throw new KernelException(
                    ErrorCode.CONFIG_ERROR, "Requested line editor provider is unavailable: " + mode);
            }
            return null;
        }
        Path bootReal;
        try {
            bootReal = trustedBootstrap.toRealPath();
        } catch (IOException invalidBoot) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR, "Cannot resolve trusted bootstrap path: " + trustedBootstrap, invalidBoot);
        }
        Enumeration<java.net.URL> resources;
        try {
            resources = loader.getResources(LINE_EDITOR_SERVICE);
        } catch (IOException failure) {
            throw new KernelException(
                ErrorCode.START_FAILED, "Failed to inspect line editor service descriptors", failure);
        }
        while (resources.hasMoreElements()) {
            java.net.URL url = resources.nextElement();
            Path container = resolveServiceContainer(url);
            if (container == null || !isTrustedLineEditorContainer(container, bootReal)) {
                continue;
            }
            List<String> declared;
            try (var stream = url.openStream();
                var reader =
                    new BufferedReader(
                        new InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8))) {
                declared = reader.lines().toList();
            } catch (IOException failure) {
                continue;
            }
            for (String rawLine : declared) {
                int hash = rawLine.indexOf('#');
                String className = (hash >= 0 ? rawLine.substring(0, hash) : rawLine).trim();
                if (className.isEmpty()) continue;
                String matchedId = null;
                for (var entry : AUDITED_LINE_EDITORS.entrySet()) {
                    if (entry.getValue().equals(className)) {
                        matchedId = entry.getKey();
                        break;
                    }
                }
                if (matchedId == null) continue;
                if (!mode.isEmpty() && !mode.equals(matchedId)) continue;
                org.espressh.jbox.LineEditorProvider verified =
                    loadVerifiedProvider(className, matchedId, loader, container);
                if (verified != null) return verified;
            }
        }
        if (!mode.isEmpty()) {
            throw new KernelException(
                ErrorCode.CONFIG_ERROR, "Requested line editor provider is unavailable: " + mode);
        }
        return null;
    }

    private static org.espressh.jbox.LineEditorProvider loadVerifiedProvider(
        String auditedClassName, String expectedId, ClassLoader loader, Path expectedContainer) {
        try {
            // Do NOT run static initializers until class identity and CodeSource provenance match.
            Class<?> candidate = Class.forName(auditedClassName, false, loader);
            if (!org.espressh.jbox.LineEditorProvider.class.isAssignableFrom(candidate)) {
                return null;
            }
            var domain = candidate.getProtectionDomain();
            var codeSource = domain == null ? null : domain.getCodeSource();
            var location = codeSource == null ? null : codeSource.getLocation();
            if (location == null) return null;
            Path actualContainer = Path.of(location.toURI()).toRealPath();
            if (!actualContainer.equals(expectedContainer)) {
                return null;
            }
            org.espressh.jbox.LineEditorProvider instance =
                candidate
                    .asSubclass(org.espressh.jbox.LineEditorProvider.class)
                    .getDeclaredConstructor()
                    .newInstance();
            return expectedId.equals(instance.id()) ? instance : null;
        } catch (ReflectiveOperationException
            | java.net.URISyntaxException
            | IOException
            | SecurityException rejected) {
            return null;
        }
    }

    private static Path resolveServiceContainer(java.net.URL serviceUrl) {
        try {
            String protocol = serviceUrl.getProtocol();
            if ("jar".equals(protocol)) {
                String spec = serviceUrl.getFile();
                int bang = spec.indexOf("!/");
                if (bang <= 0) return null;
                java.net.URL jarUrl = new java.net.URI(spec.substring(0, bang)).toURL();
                if (!"file".equals(jarUrl.getProtocol())) return null;
                return Path.of(jarUrl.toURI()).toRealPath();
            }
            if ("file".equals(protocol)) {
                Path file = Path.of(serviceUrl.toURI()).toRealPath();
                String suffix = LINE_EDITOR_SERVICE.replace('/', File.separatorChar);
                String full = file.toString();
                if (!full.endsWith(File.separator + suffix)) return null;
                Path root = Path.of(full.substring(0, full.length() - suffix.length() - 1));
                return root.toRealPath();
            }
            return null;
        } catch (Exception invalid) {
            return null;
        }
    }

    private static boolean isTrustedLineEditorContainer(Path container, Path trustedBootstrap) {
        try {
            if (Files.isRegularFile(trustedBootstrap)) {
                Path parent = trustedBootstrap.getParent();
                if (parent == null) return false;
                Path libDir = parent.resolve("lib");
                if (!Files.isDirectory(libDir)) return false;
                Path realLib = libDir.toRealPath();
                String fileName = container.getFileName() == null ? "" : container.getFileName().toString();
                return Files.isRegularFile(container)
                    && realLib.equals(container.getParent())
                    && fileName.startsWith("jvk-mod-jline-")
                    && fileName.endsWith(".jar");
            }
            if (Files.isDirectory(trustedBootstrap)) {
                // Reactor test layout: <repo>/runtime/target/classes -> sibling <repo>/jvk-mod-jline/target/classes
                // or <repo>/runtime/target/lib/jvk-mod-jline-*.jar.
                Path targetDir = trustedBootstrap.getParent();
                if (targetDir != null) {
                    Path libDir = targetDir.resolve("lib");
                    if (Files.isDirectory(libDir)) {
                        String fileName =
                            container.getFileName() == null ? "" : container.getFileName().toString();
                        if (Files.isRegularFile(container)
                            && libDir.toRealPath().equals(container.getParent())
                            && fileName.startsWith("jvk-mod-jline-")
                            && fileName.endsWith(".jar")) {
                            return true;
                        }
                    }
                    Path runtimeModule = targetDir.getParent();
                    Path repoRoot = runtimeModule == null ? null : runtimeModule.getParent();
                    if (repoRoot != null) {
                        Path siblingTarget = repoRoot.resolve("jvk-mod-jline/target");
                        Path siblingClasses = siblingTarget.resolve("classes");
                        if (Files.isDirectory(siblingClasses)
                            && siblingClasses.toRealPath().equals(container)) {
                            return true;
                        }
                        if (Files.isDirectory(siblingTarget)) {
                            String fileName =
                                container.getFileName() == null ? "" : container.getFileName().toString();
                            if (Files.isRegularFile(container)
                                && siblingTarget.toRealPath().equals(container.getParent())
                                && fileName.startsWith("jvk-mod-jline-")
                                && fileName.endsWith(".jar")) {
                                return true;
                            }
                        }
                    }
                }
            }
            return false;
        } catch (IOException failure) {
            return false;
        }
    }

    /** Embedding entry with explicit trusted-bootstrap location. No public Guest syscall is added. */
    public static int run(Prepared prepared,Path bootstrap,PrintStream diagnostics) throws Exception {
        try(var resources=new BootResources(prepared.boot().artifact())) {
            if(resources.read("/etc/runtime_dir.json").isPresent())
                throw new KernelException(ErrorCode.CONFIG_ERROR,"runtime_dir.json discovery schema is not implemented");
            boolean hostJboxBoot =
                Boolean.getBoolean("espressh.hostruntime")
                    && HostRuntime.isBuiltInJboxBoot(prepared.entryClass(), prepared.boot().target())
                    && prepared.boot().artifact().toRealPath().equals(bootstrap.toRealPath());
            org.espressh.jbox.LineEditorProvider lineEditor =
                hostJboxBoot ? discoverLineEditorProvider(System.getProperty("espressh.lineeditor"), bootstrap) : null;
            try(var kernel=new JVK(prepared.hostJavaHome(),bootstrap,new JVK.Frontend(true,new VirtualTerminalService.Size(80,24),System.out,System.err,8192),terminalLimit(),hostJboxBoot,lineEditor)) {
                try(var console=new HostConsole(kernel.terminals(),() -> {var t=kernel.initialTerminal();return t==null?null:t.terminal();},System.in,diagnostics)) {
                console.start();
                var plan=prepared.boot();var argv=new ArrayList<String>();
                argv.add(prepared.entryClass()+":"+plan.target());argv.addAll(plan.arguments());
                var launch=new LaunchRequest("host",argv,plan.cwd(),plan.environment(),List.of(plan.artifact()));
                EspressoRuntimeProvider.Execution execution;
                if(hostJboxBoot && plan.target().equals("esh")) {
                    execution=kernel.startInitTerminal(launch,true,new VirtualTerminalService.Size(80,24),System.out,System.err,8192).execution();
                } else {
                    execution=kernel.startInit(launch);
                }
                var shellArgv=new ArrayList<String>();
                shellArgv.add(prepared.entryClass()+":esh");
                var shellTemplate=new LaunchRequest("host",shellArgv,plan.cwd(),plan.environment(),List.of(plan.artifact()));
                String browserProp=System.getProperty("espressh.frontend.browser","").trim();
                Path browserPath = switch (browserProp) {
                    case "" -> org.espressh.runtime.frontend.XtermFrontendProvider.desktopBrowser();
                    case "manual" -> null;
                    default -> Path.of(browserProp);
                };
                boolean interactiveConsole=System.console()!=null||Boolean.getBoolean("espressh.frontend.xterm.interactive");
                try(var frontends=new HostFrontendRegistry(kernel,prepared.hostJavaHome(),bootstrap,shellTemplate,diagnostics,browserPath,interactiveConsole)) {
                    kernel.setFrontendOpener(frontends::open);
                    startConfiguredFrontends(kernel,frontends,diagnostics);
                    execution.cleanupCompletion().get();
                    var outcome=execution.process().await();
                    var stopped=kernel.requestShutdown(java.time.Duration.ofSeconds(10)).get();
                    if(!stopped.complete())throw new KernelException(ErrorCode.TIMEOUT,"JVK shutdown unconfirmed: "+stopped.unconfirmed());
                    if(outcome.state()==ProcessState.EXITED)return outcome.exitCode();
                    diagnostics.println("INIT_FAILED: "+outcome.state()+" "+outcome.error()+" "+outcome.message());
                    if(execution.diagnosticCause()!=null)diagnostics.println("INIT_CAUSE: "+execution.diagnosticCause());
                    return outcome.state()==ProcessState.CANCELLED?137:1;
                }
                }
            }
        }
    }

    static void startConfiguredFrontends(JVK kernel, HostFrontendRegistry frontends, PrintStream diagnostics) {
        String spec=System.getProperty("espressh.frontend","").trim();
        if(spec.isEmpty()||spec.equalsIgnoreCase("console"))return;
        List<String> requested=new ArrayList<>();
        for(String part:spec.split(",")) {
            String id=part.trim().toLowerCase(Locale.ROOT);
            if(!id.isEmpty()&&!id.equals("console"))requested.add(id);
        }
        if(requested.isEmpty())return;
        int windows;
        try {
            windows=Integer.parseInt(System.getProperty("espressh.frontend.windows","1"));
            if(windows<=0)throw new NumberFormatException("must be positive");
        } catch(NumberFormatException invalid) {
            throw new KernelException(ErrorCode.CONFIG_ERROR,"Invalid espressh.frontend.windows");
        }
        // Wait briefly for initialTerminal when booting via jbox:init so PID 1 is ready.
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while(kernel.initialTerminal()==null && System.nanoTime()<deadline) {
            try { Thread.sleep(20); } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
        }
        for(String id:requested) {
            if(!"awterm".equals(id)&&!"xterm".equals(id)) {
                diagnostics.println("FRONTEND_UNAVAILABLE: "+id+": Unsupported frontend provider");
                continue;
            }
            if(!frontends.isAvailable(id)) {
                diagnostics.println("FRONTEND_UNAVAILABLE: "+id+": Provider prerequisites are not available (Host Console preserved)");
                continue;
            }
            try {
                for(int i=0;i<windows;i++) {
                    frontends.open(id);
                }
                break; // Explicit fallback order: stop after the first requested frontend succeeds.
            } catch(KernelException failure) {
                diagnostics.println(failure.getMessage());
            }
        }
    }

    static Path resolveAwtermDir(Path bootstrap) {
        return HostFrontendRegistry.resolveAwtermDir(bootstrap);
    }

    private static int terminalLimit() {
        try {
            int limit=Integer.parseInt(System.getProperty("espressh.vts.maxTerminals","64"));
            if(limit<=0)throw new NumberFormatException("must be positive");
            return limit;
        } catch(NumberFormatException invalid) {
            throw new KernelException(ErrorCode.CONFIG_ERROR,"Invalid espressh.vts.maxTerminals");
        }
    }

    public static void main(String[] args) {
        int status;
        try {
            Path artifact=Path.of(HostLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            var prepared=prepare(artifact,List.of(args),Path.of(System.getProperty("user.dir")),System.getenv());
            status=run(prepared,artifact,System.err);
        } catch(Exception failure) {
            String code=failure instanceof KernelException kernel?kernel.code().name():"START_FAILED";
            System.err.println("panic: "+code+": "+failure.getMessage());status=1;
        } catch(LinkageError failure) {System.err.println("panic: START_FAILED: "+failure);status=1;}
        System.exit(status);
    }
}

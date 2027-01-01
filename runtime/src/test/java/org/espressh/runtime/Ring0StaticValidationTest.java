package org.espressh.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.espressh.jbox.coreutils.CoreutilsRegistry;
import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M1 §2.2 Ring 0 Static Bytecode Validation Layer.
 *
 * <p>Parses compiled JVMS {@code .class} constant pools and field tables directly (compatible with
 * {@code --release 17}, zero external bytecode library dependency) with zero whole-class or
 * whole-package exemptions:
 *
 * <ul>
 *   <li>Computes the full transitive class closure reachable from {@code HostRuntime}, {@code
 *       HostPosix}, {@code JBoxHost}, {@code org.espressh.jbox.coreutils.*}, and {@code
 *       org.espressh.jline.*}.
 *   <li>Forbids references to {@code org.espressh.jbox.guest.*} or the {@code org.espressh.jbox.JBox}
 *       Guest facade from any Ring 0 class.
 *   <li>Forbids {@code System.in/out/err}, {@code System.exit}, {@code System.setProperty}, {@code
 *       System.getProperty}, {@code System.getenv}, {@code ProcessBuilder}, {@code Runtime.exec},
 *       and unaudited {@code ClassLoader}/{@code Class.forName} usage.
 *   <li>Forbids mutable {@code static} fields across Ring 0 classes (only {@code static final}
 *       immutable constants and {@code CommandScope}'s single {@code ThreadLocal} are permitted).
 *   <li>Enforces that {@code org.espressh.jbox.coreutils.*} has zero dependencies on {@code
 *       org.espressh.api.*} ({@code JvkSystem}) or {@code org.espressh.jbox.*} shell classes.
 * </ul>
 */
class Ring0StaticValidationTest {
  private record FieldInfo(String name, String descriptor, int accessFlags) {}

  private record MemberRef(String owner, String name, String descriptor) {}

  private record ParsedClass(
      String internalName,
      Set<String> referencedClasses,
      List<MemberRef> fieldRefs,
      List<MemberRef> methodRefs,
      List<FieldInfo> declaredFields) {}

  private static final Set<String> FORBIDDEN_SYSTEM_METHODS =
      Set.of(
          "exit",
          "setIn",
          "setOut",
          "setErr",
          "setProperty",
          "setProperties",
          "clearProperty",
          "getProperty",
          "getProperties",
          "getenv");

  private static final Set<String> ALLOWED_STATIC_FINAL_DESCRIPTORS =
      Set.of(
          "Ljava/lang/String;",
          "Ljava/util/Set;",
          "Ljava/time/format/DateTimeFormatter;",
          "I",
          "J",
          "Z");

  private static final Set<String> FORBIDDEN_NETWORK_CLASSES =
      Set.of(
          "java/net/NetworkInterface",
          "java/net/InetAddress",
          "java/net/Socket",
          "java/net/ServerSocket",
          "java/net/DatagramSocket",
          "java/net/MulticastSocket",
          "java/net/URLConnection",
          "java/net/HttpURLConnection",
          "java/nio/channels/SocketChannel",
          "java/nio/channels/ServerSocketChannel",
          "java/nio/channels/DatagramChannel");

  private static final Set<String> SHELL_AND_LIFECYCLE_TARGETS =
      Set.of("init", "esh", "shutdown", "true", "false", "echo", "pwd", "ps", "top");

  private static final Set<String> FORBIDDEN_NET_TARGETS =
      Set.of("ifconfig", "ping", "nc", "netstat", "curl", "wget");

  @Test
  void ring0ClosureObeysAllStaticRedLinesAndPackageBoundaries() throws Exception {
    Path runtimeRoot = Path.of("").toAbsolutePath();
    Path repoRoot =
        Files.exists(runtimeRoot.resolve("jbox")) ? runtimeRoot : runtimeRoot.getParent();
    Path apiClasses = repoRoot.resolve("jvk-api/target/classes");
    Path coreClasses = repoRoot.resolve("core/target/classes");
    Path jboxClasses = repoRoot.resolve("jbox/target/classes");
    Path jlineClasses = repoRoot.resolve("jvk-mod-jline/target/classes");
    Path runtimeClasses = repoRoot.resolve("runtime/target/classes");

    assertTrue(Files.isDirectory(apiClasses), "Missing jvk-api classes: " + apiClasses);
    assertTrue(Files.isDirectory(coreClasses), "Missing core classes: " + coreClasses);
    assertTrue(Files.isDirectory(jboxClasses), "Missing jbox classes: " + jboxClasses);
    assertTrue(Files.isDirectory(jlineClasses), "Missing jvk-mod-jline classes: " + jlineClasses);
    assertTrue(Files.isDirectory(runtimeClasses), "Missing runtime classes: " + runtimeClasses);

    // Microkernel purity (§6.2): jvk-api and core must contain zero jbox.spi / Applet / HostRuntime types.
    Map<String, ParsedClass> kernelIndex = new LinkedHashMap<>();
    indexDirectory(apiClasses, kernelIndex);
    indexDirectory(coreClasses, kernelIndex);
    for (var entry : kernelIndex.entrySet()) {
      String clsName = entry.getKey();
      assertFalse(
          clsName.contains("IoContext")
              || clsName.contains("FsContext")
              || clsName.contains("Applet")
              || clsName.contains("HostRuntime"),
          "Microkernel class must not define Ring 0 applet contract type: " + clsName);
      for (String ref : entry.getValue().referencedClasses()) {
        assertFalse(
            ref.startsWith("org/espressh/jbox/") || ref.equals("org/espressh/runtime/HostRuntime"),
            "Microkernel class " + clsName + " must not reference " + ref);
      }
    }

    Map<String, ParsedClass> index = new LinkedHashMap<>();
    indexDirectory(jboxClasses, index);
    indexDirectory(jlineClasses, index);
    indexDirectory(runtimeClasses, index);

    // Confirm Guest adapter exists separately and HostPosix is removed.
    assertTrue(
        index.containsKey("org/espressh/jbox/guest/GuestJBox"),
        "Expected isolated GuestJBox adapter class");
    assertFalse(
        index.containsKey("org/espressh/runtime/HostPosix"),
        "M2 must completely remove HostPosix");

    // HostRuntime whitelist integrity (§4.1): every non-shell target must map to a real Applet
    // implementation, and zero jbox.net targets may appear in the whitelist.
    Set<String> allowed = HostRuntime.allowedTargets();
    for (String target : allowed) {
      assertFalse(
          FORBIDDEN_NET_TARGETS.contains(target),
          "HostRuntime whitelist must never include network target: " + target);
      if (!SHELL_AND_LIFECYCLE_TARGETS.contains(target)) {
        assertTrue(
            CoreutilsRegistry.names().contains(target),
            "HostRuntime whitelist target must be registered in CoreutilsRegistry: " + target);
        Applet<FsContext> applet = CoreutilsRegistry.find(target);
        assertNotNull(applet, "Missing Applet implementation for whitelist target: " + target);
      }
    }
    for (String coreutil : CoreutilsRegistry.names()) {
      assertTrue(
          allowed.contains(coreutil),
          "CoreutilsRegistry target missing from HostRuntime whitelist: " + coreutil);
    }

    // Seed Ring 0 roots: HostRuntime, JBoxHost, all jbox.spi.*, all jbox.coreutils.*, all jline.*.
    List<String> seeds = new ArrayList<>();
    seeds.add("org/espressh/runtime/HostRuntime");
    seeds.add("org/espressh/jbox/JBoxHost");
    for (String name : index.keySet()) {
      if (name.startsWith("org/espressh/jbox/spi/")
          || name.startsWith("org/espressh/jbox/coreutils/")
          || name.startsWith("org/espressh/jline/")
          || name.startsWith("org/espressh/runtime/HostRuntime$")) {
        seeds.add(name);
      }
    }
    for (String seed : seeds) {
      assertTrue(index.containsKey(seed), "Missing Ring 0 seed class: " + seed);
    }

    Set<String> ring0Closure = computeRing0Closure(index, seeds);
    assertTrue(
        ring0Closure.contains("org/espressh/jbox/Esh"),
        "Closure must reach Esh from HostRuntime/JBoxHost");
    assertTrue(
        ring0Closure.contains("org/espressh/jbox/coreutils/Cat"),
        "Closure must reach coreutils/Cat");
    assertTrue(
        ring0Closure.contains("org/espressh/jbox/coreutils/Listing"),
        "Closure must reach coreutils/Listing");

    List<String> violations = analyzeRing0Closure(index, ring0Closure);

    // Ensure NO class anywhere in jbox or runtime references org.jline.* directly.
    for (var entry : index.entrySet()) {
      String clsName = entry.getKey();
      if (clsName.startsWith("org/espressh/jline/")) continue;
      for (String ref : entry.getValue().referencedClasses()) {
        if (ref.startsWith("org/jline/")) {
          violations.add(clsName + " directly references org.jline.*: " + ref);
        }
      }
    }

    // 6. Verify jbox and runtime do not bundle jvk-mod-jline service registration.
    assertFalse(
        Files.exists(
            jboxClasses.resolve("META-INF/services/org.espressh.jbox.LineEditorProvider")),
        "jbox must not bundle optional LineEditorProvider registration");
    assertFalse(
        Files.exists(
            runtimeClasses.resolve("META-INF/services/org.espressh.jbox.LineEditorProvider")),
        "runtime must not bundle optional LineEditorProvider registration");
    assertTrue(
        Files.isRegularFile(
            jlineClasses.resolve("META-INF/services/org.espressh.jbox.LineEditorProvider")),
        "jvk-mod-jline must provide LineEditorProvider registration");

    assertEquals(
        List.of(),
        violations,
        () -> "Ring 0 static validation violations:\n" + String.join("\n", violations));
  }

  /**
   * Phase 2 negative Build Gate verification (§5): compiles deliberately violating classes into a
   * temporary directory and confirms every §4.1 rule triggers a hard violation.
   */
  @Test
  void negativeViolationSamplesAreRejectedByBuildGate(@TempDir Path temp) throws Exception {
    Path runtimeRoot = Path.of("").toAbsolutePath();
    Path repoRoot =
        Files.exists(runtimeRoot.resolve("jbox")) ? runtimeRoot : runtimeRoot.getParent();
    String cp =
        repoRoot.resolve("jvk-api/target/classes")
            + java.io.File.pathSeparator
            + repoRoot.resolve("jbox/target/classes");

    // 1. Global System.out access
    assertViolationTriggered(
        temp,
        "case1",
        cp,
        "org/espressh/jbox/coreutils/BadSystemOut.java",
        "org/espressh/jbox/coreutils/BadSystemOut",
        """
        package org.espressh.jbox.coreutils;
        public final class BadSystemOut {
          public static void ping() { System.out.println("leak"); }
        }
        """,
        "System.out");

    // 2. Host process escape (ProcessBuilder)
    assertViolationTriggered(
        temp,
        "case2",
        cp,
        "org/espressh/jbox/coreutils/BadProcessBuilder.java",
        "org/espressh/jbox/coreutils/BadProcessBuilder",
        """
        package org.espressh.jbox.coreutils;
        public final class BadProcessBuilder {
          public static Object spawn() { return new ProcessBuilder("ls"); }
        }
        """,
        "ProcessBuilder");

    // 3. Implicit working directory (Path.of / new File)
    assertViolationTriggered(
        temp,
        "case3",
        cp,
        "org/espressh/jbox/coreutils/BadImplicitPath.java",
        "org/espressh/jbox/coreutils/BadImplicitPath",
        """
        package org.espressh.jbox.coreutils;
        import java.nio.file.Path;
        public final class BadImplicitPath {
          public static Path readRel() { return Path.of("relative.txt"); }
        }
        """,
        "Path.of");

    // 4. Mutable static field
    assertViolationTriggered(
        temp,
        "case4",
        cp,
        "org/espressh/jbox/coreutils/BadStaticState.java",
        "org/espressh/jbox/coreutils/BadStaticState",
        """
        package org.espressh.jbox.coreutils;
        import java.util.HashMap;
        import java.util.Map;
        public final class BadStaticState {
          private static final Map<String, String> LEAK = new HashMap<>();
          public static int size() { return LEAK.size(); }
        }
        """,
        "mutable type");

    // 5. Direct network access (java.net.Socket)
    assertViolationTriggered(
        temp,
        "case5",
        cp,
        "org/espressh/jbox/coreutils/BadNetwork.java",
        "org/espressh/jbox/coreutils/BadNetwork",
        """
        package org.espressh.jbox.coreutils;
        import java.net.InetAddress;
        public final class BadNetwork {
          public static Object lookup() throws Exception { return InetAddress.getLoopbackAddress(); }
        }
        """,
        "forbidden network class");

    // 6. jbox.spi reverse dependency on jbox.coreutils
    assertViolationTriggered(
        temp,
        "case6",
        cp,
        "org/espressh/jbox/spi/BadSpiReverseDep.java",
        "org/espressh/jbox/spi/BadSpiReverseDep",
        """
        package org.espressh.jbox.spi;
        import org.espressh.jbox.coreutils.Cat;
        public final class BadSpiReverseDep {
          public static Object ref() { return new Cat(); }
        }
        """,
        "jbox.spi must depend only on standard JDK");

    // 7. jbox.coreutils depending on jvk-api
    assertViolationTriggered(
        temp,
        "case7",
        cp,
        "org/espressh/jbox/coreutils/BadJvkDep.java",
        "org/espressh/jbox/coreutils/BadJvkDep",
        """
        package org.espressh.jbox.coreutils;
        import org.espressh.api.JvkSystem;
        public final class BadJvkDep {
          public static Object grab(JvkSystem sys) { return sys; }
        }
        """,
        "must not depend on jvk-api");

    // 8. HostRuntime referencing org.espressh.jbox.net.*
    Path case8Src = temp.resolve("case8/src");
    Path case8Out = temp.resolve("case8/out");
    Files.createDirectories(case8Src.resolve("org/espressh/jbox/net"));
    Files.createDirectories(case8Src.resolve("org/espressh/runtime"));
    Files.createDirectories(case8Out);
    Path netFile = case8Src.resolve("org/espressh/jbox/net/FakePing.java");
    Path hrFile = case8Src.resolve("org/espressh/runtime/HostRuntimeFake.java");
    Files.writeString(
        netFile,
        "package org.espressh.jbox.net; public final class FakePing {}",
        java.nio.charset.StandardCharsets.UTF_8);
    Files.writeString(
        hrFile,
        """
        package org.espressh.runtime;
        import org.espressh.jbox.net.FakePing;
        public final class HostRuntimeFake {
          public static Object leak() { return new FakePing(); }
        }
        """,
        java.nio.charset.StandardCharsets.UTF_8);
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertEquals(
        0,
        compiler.run(
            null, null, null, "--release", "17", "-d", case8Out.toString(),
            netFile.toString(), hrFile.toString()));
    Map<String, ParsedClass> case8Index = new LinkedHashMap<>();
    indexDirectory(case8Out, case8Index);
    List<String> case8Violations =
        analyzeRing0Closure(case8Index, Set.of("org/espressh/runtime/HostRuntimeFake"));
    assertTrue(
        case8Violations.stream().anyMatch(v -> v.contains("org/espressh/jbox/net/")),
        "Expected jbox.net whitelist violation, got: " + case8Violations);
  }

  private static void assertViolationTriggered(
      Path temp,
      String caseName,
      String classpath,
      String relSourcePath,
      String internalClassName,
      String source,
      String expectedMessageFragment)
      throws Exception {
    Path srcFile = temp.resolve(caseName + "/src/" + relSourcePath);
    Path outDir = temp.resolve(caseName + "/out");
    Files.createDirectories(srcFile.getParent());
    Files.createDirectories(outDir);
    Files.writeString(srcFile, source, java.nio.charset.StandardCharsets.UTF_8);
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "JDK JavaCompiler required for negative Build Gate tests");
    int rc =
        compiler.run(
            null,
            null,
            null,
            "--release",
            "17",
            "-cp",
            classpath,
            "-d",
            outDir.toString(),
            srcFile.toString());
    assertEquals(0, rc, "Negative sample must compile: " + caseName);
    Map<String, ParsedClass> sampleIndex = new LinkedHashMap<>();
    indexDirectory(outDir, sampleIndex);
    List<String> violations = analyzeRing0Closure(sampleIndex, Set.of(internalClassName));
    assertTrue(
        violations.stream().anyMatch(v -> v.contains(expectedMessageFragment)),
        () ->
            "Case "
                + caseName
                + " expected violation containing ["
                + expectedMessageFragment
                + "], got: "
                + violations);
  }

  private static Set<String> computeRing0Closure(
      Map<String, ParsedClass> index, Collection<String> seeds) {
    Deque<String> queue = new ArrayDeque<>();
    Set<String> closure = new LinkedHashSet<>();
    for (String seed : seeds) {
      if (closure.add(seed)) queue.add(seed);
    }
    while (!queue.isEmpty()) {
      String current = queue.removeFirst();
      ParsedClass parsed = index.get(current);
      if (parsed == null) continue;
      for (String ref : parsed.referencedClasses()) {
        if ((ref.startsWith("org/espressh/jbox/")
                || ref.startsWith("org/espressh/jline/")
                || ref.startsWith("org/espressh/runtime/HostRuntime"))
            && index.containsKey(ref)
            && closure.add(ref)) {
          queue.add(ref);
        }
      }
    }
    return closure;
  }

  private static List<String> analyzeRing0Closure(
      Map<String, ParsedClass> index, Set<String> ring0Closure) {
    List<String> violations = new ArrayList<>();
    for (String clsName : ring0Closure) {
      ParsedClass cls = index.get(clsName);
      if (cls == null) continue;

      // 1. No Guest adapter, JBox Guest facade, jbox.net, ProcessBuilder, URLClassLoader, or direct network APIs.
      for (String ref : cls.referencedClasses()) {
        if (ref.startsWith("org/espressh/jbox/guest/") || ref.equals("org/espressh/jbox/JBox")) {
          violations.add(clsName + " references Guest entry class " + ref);
        }
        if (ref.startsWith("org/espressh/jbox/net/")) {
          violations.add(clsName + " references Ring 3 network package " + ref);
        }
        if (ref.equals("java/lang/ProcessBuilder")
            || ref.equals("java/net/URLClassLoader")) {
          violations.add(clsName + " references forbidden class " + ref);
        }
        if (FORBIDDEN_NETWORK_CLASSES.contains(ref) || ref.startsWith("java/net/http/")) {
          violations.add(clsName + " references forbidden network class " + ref);
        }
      }

      // 2. No System.in / System.out / System.err field access.
      for (MemberRef f : cls.fieldRefs()) {
        if (f.owner().equals("java/lang/System")
            && (f.name().equals("in") || f.name().equals("out") || f.name().equals("err"))) {
          violations.add(clsName + " accesses global stream System." + f.name());
        }
      }

      // 3. No System.exit / setProperty / getProperty / getenv / Runtime.exec / Class.forName / implicit Path.of / new File.
      for (MemberRef m : cls.methodRefs()) {
        if (m.owner().equals("java/lang/System") && FORBIDDEN_SYSTEM_METHODS.contains(m.name())) {
          violations.add(clsName + " calls forbidden System." + m.name() + m.descriptor());
        }
        if (m.owner().equals("java/lang/Runtime")
            && (m.name().equals("exec") || m.name().equals("exit") || m.name().equals("halt"))) {
          violations.add(clsName + " calls forbidden Runtime." + m.name() + m.descriptor());
        }
        if (m.owner().equals("java/lang/Class") && m.name().equals("forName")) {
          violations.add(clsName + " calls unaudited Class.forName");
        }
        if (m.owner().equals("java/lang/ClassLoader") && m.name().equals("defineClass")) {
          violations.add(clsName + " calls unaudited ClassLoader.defineClass");
        }
        if (m.owner().equals("org/espressh/api/JvkSystem") && m.name().equals("current")) {
          violations.add(clsName + " calls Guest-only JvkSystem.current()");
        }
        if (clsName.startsWith("org/espressh/jbox/")) {
          if (m.owner().equals("java/nio/file/Path") && m.name().equals("of")) {
            violations.add(clsName + " calls implicit-cwd Path.of" + m.descriptor());
          }
          if (m.owner().equals("java/nio/file/Paths") && m.name().equals("get")) {
            violations.add(clsName + " calls implicit-cwd Paths.get" + m.descriptor());
          }
          if (m.owner().equals("java/io/File") && m.name().equals("<init>")) {
            violations.add(clsName + " calls implicit-cwd new File" + m.descriptor());
          }
        }
      }

      // 4. No mutable static fields (only static final immutable constants, plus CommandScope.ACTIVE).
      for (FieldInfo field : cls.declaredFields()) {
        if (!Modifier.isStatic(field.accessFlags())) continue;
        if ((field.accessFlags() & 0x1000) != 0) continue; // ACC_SYNTHETIC ($assertionsDisabled, switch maps)
        if (!Modifier.isFinal(field.accessFlags())) {
          violations.add(clsName + " declares non-final static field " + field.name());
          continue;
        }
        boolean allowedThreadLocal =
            clsName.equals("org/espressh/jbox/coreutils/CommandScope")
                && field.name().equals("ACTIVE")
                && field.descriptor().equals("Ljava/lang/ThreadLocal;");
        if (!allowedThreadLocal && !ALLOWED_STATIC_FINAL_DESCRIPTORS.contains(field.descriptor())) {
          violations.add(
              clsName
                  + " declares static field of potentially mutable type: "
                  + field.name()
                  + " "
                  + field.descriptor());
        }
      }

      // 5. Internal package boundary: jbox.spi is pure JDK only; jbox.coreutils may only depend on JDK + jbox.spi.
      if (clsName.startsWith("org/espressh/jbox/spi/")) {
        for (String ref : cls.referencedClasses()) {
          if (!ref.startsWith("java/") && !ref.startsWith("org/espressh/jbox/spi/")) {
            violations.add(
                clsName + " in jbox.spi must depend only on standard JDK and jbox.spi: " + ref);
          }
        }
      }
      if (clsName.startsWith("org/espressh/jbox/coreutils/")) {
        for (String ref : cls.referencedClasses()) {
          if (ref.startsWith("org/espressh/api/") || ref.startsWith("org/espressh/vts/")) {
            violations.add(clsName + " in coreutils must not depend on jvk-api: " + ref);
          }
          if (ref.startsWith("org/espressh/jbox/")
              && !ref.startsWith("org/espressh/jbox/coreutils/")
              && !ref.startsWith("org/espressh/jbox/spi/")) {
            violations.add(clsName + " in coreutils must not depend on jbox shell class: " + ref);
          }
        }
      }

      // 5b. Non-jvk-mod-jline classes (jbox and runtime) must have ZERO org.jline.* references.
      if (!clsName.startsWith("org/espressh/jline/")) {
        for (String ref : cls.referencedClasses()) {
          if (ref.startsWith("org/jline/") || ref.startsWith("org/espressh/jline/")) {
            violations.add(clsName + " must not depend on JLine outside jvk-mod-jline: " + ref);
          }
        }
      }
    }
    return violations;
  }

  private static void indexDirectory(Path root, Map<String, ParsedClass> out) throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path file : walk.filter(p -> p.toString().endsWith(".class")).toList()) {
        ParsedClass parsed = parseClassFile(file);
        out.put(parsed.internalName(), parsed);
      }
    }
  }

  private static ParsedClass parseClassFile(Path file) throws IOException {
    try (InputStream raw = Files.newInputStream(file);
        DataInputStream in = new DataInputStream(raw)) {
      if (in.readInt() != 0xCAFEBABE) {
        throw new IOException("Invalid class magic: " + file);
      }
      in.readUnsignedShort(); // minor
      in.readUnsignedShort(); // major
      int cpCount = in.readUnsignedShort();
      String[] utf8 = new String[cpCount];
      int[] classNameIndex = new int[cpCount];
      int[] nameAndTypeName = new int[cpCount];
      int[] nameAndTypeDesc = new int[cpCount];
      List<int[]> rawFieldRefs = new ArrayList<>();
      List<int[]> rawMethodRefs = new ArrayList<>();

      for (int i = 1; i < cpCount; i++) {
        int tag = in.readUnsignedByte();
        switch (tag) {
          case 1 -> utf8[i] = in.readUTF();
          case 3, 4 -> in.skipBytes(4);
          case 5, 6 -> {
            in.skipBytes(8);
            i++;
          }
          case 7 -> classNameIndex[i] = in.readUnsignedShort();
          case 8, 16, 19, 20 -> in.skipBytes(2);
          case 9 -> rawFieldRefs.add(new int[] {in.readUnsignedShort(), in.readUnsignedShort()});
          case 10, 11 ->
              rawMethodRefs.add(new int[] {in.readUnsignedShort(), in.readUnsignedShort()});
          case 12 -> {
            nameAndTypeName[i] = in.readUnsignedShort();
            nameAndTypeDesc[i] = in.readUnsignedShort();
          }
          case 15 -> in.skipBytes(3);
          case 17, 18 -> in.skipBytes(4);
          default -> throw new IOException("Unknown constant-pool tag " + tag + " in " + file);
        }
      }

      in.readUnsignedShort(); // access_flags
      int thisClass = in.readUnsignedShort();
      int superClass = in.readUnsignedShort();
      int interfacesCount = in.readUnsignedShort();
      for (int i = 0; i < interfacesCount; i++) in.readUnsignedShort();

      String internalName = utf8[classNameIndex[thisClass]];
      Set<String> referencedClasses = new LinkedHashSet<>();
      if (superClass > 0 && classNameIndex[superClass] > 0) {
        addTypeName(utf8[classNameIndex[superClass]], referencedClasses);
      }
      for (int i = 1; i < cpCount; i++) {
        if (classNameIndex[i] > 0 && i != thisClass) {
          addTypeName(utf8[classNameIndex[i]], referencedClasses);
        }
      }

      List<MemberRef> fieldRefs = new ArrayList<>(rawFieldRefs.size());
      for (int[] ref : rawFieldRefs) {
        String owner = utf8[classNameIndex[ref[0]]];
        String name = utf8[nameAndTypeName[ref[1]]];
        String desc = utf8[nameAndTypeDesc[ref[1]]];
        addDescriptorTypes(desc, referencedClasses);
        fieldRefs.add(new MemberRef(owner, name, desc));
      }

      List<MemberRef> methodRefs = new ArrayList<>(rawMethodRefs.size());
      for (int[] ref : rawMethodRefs) {
        String owner = utf8[classNameIndex[ref[0]]];
        String name = utf8[nameAndTypeName[ref[1]]];
        String desc = utf8[nameAndTypeDesc[ref[1]]];
        addDescriptorTypes(desc, referencedClasses);
        methodRefs.add(new MemberRef(owner, name, desc));
      }

      int fieldsCount = in.readUnsignedShort();
      List<FieldInfo> declaredFields = new ArrayList<>(fieldsCount);
      for (int i = 0; i < fieldsCount; i++) {
        int flags = in.readUnsignedShort();
        String name = utf8[in.readUnsignedShort()];
        String desc = utf8[in.readUnsignedShort()];
        addDescriptorTypes(desc, referencedClasses);
        skipAttributes(in);
        declaredFields.add(new FieldInfo(name, desc, flags));
      }

      int methodsCount = in.readUnsignedShort();
      for (int i = 0; i < methodsCount; i++) {
        in.readUnsignedShort(); // flags
        in.readUnsignedShort(); // name
        String desc = utf8[in.readUnsignedShort()];
        addDescriptorTypes(desc, referencedClasses);
        skipAttributes(in);
      }

      return new ParsedClass(internalName, referencedClasses, fieldRefs, methodRefs, declaredFields);
    }
  }

  private static void skipAttributes(DataInputStream in) throws IOException {
    int count = in.readUnsignedShort();
    for (int i = 0; i < count; i++) {
      in.readUnsignedShort(); // attribute_name_index
      int len = in.readInt();
      in.skipNBytes(len);
    }
  }

  private static void addTypeName(String raw, Set<String> out) {
    if (raw == null || raw.isEmpty()) return;
    if (raw.startsWith("[")) {
      addDescriptorTypes(raw, out);
    } else {
      out.add(raw);
    }
  }

  private static void addDescriptorTypes(String desc, Set<String> out) {
    if (desc == null) return;
    int idx = 0;
    while (idx < desc.length()) {
      char c = desc.charAt(idx);
      if (c == 'L') {
        int semi = desc.indexOf(';', idx + 1);
        if (semi > idx + 1) {
          out.add(desc.substring(idx + 1, semi));
          idx = semi + 1;
          continue;
        }
      }
      idx++;
    }
  }
}

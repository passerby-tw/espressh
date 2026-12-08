package org.espressh.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;
import org.espressh.core.JarEntryPlan;
import org.espressh.core.LaunchRequest;

/** Exact current-artifact recognition, never a search or a manifest-based authority. */
final class PackagedShell {
    static final String DISPATCHER = "org.espressh.jbox.JBox";
    private PackagedShell() {}

    static boolean matches(LaunchRequest request, Path bootstrap) {
        if (!request.argv().get(0).equals("-jar") || request.argv().size() < 2) return false;
        return isDistributionJar(request.cwd().resolve(request.argv().get(1)), bootstrap);
    }

    static boolean isDistributionJar(Path jar, Path bootstrap) {
        try {
            if (!Files.isSameFile(jar, bootstrap)) return false;
            try (var file = new JarFile(jar.toFile())) {
                var manifest = file.getManifest();
                return manifest != null
                        && Espressh.class.getName().equals(manifest.getMainAttributes().getValue("Main-Class"))
                        && file.getJarEntry("org/espressh/jbox/JBox.class") != null;
            }
        } catch (IOException | InvalidPathException unavailable) {
            // Ordinary JAR failures retain their original entry-resolution/cleanup path.
            return false;
        }
    }

    /** Exclude Host-only optional runtime Class-Path entries when launching the distribution JAR in Guest. */
    static JarEntryPlan distributionPlan(Path jar) {
        try {
            return new JarEntryPlan(Espressh.class.getName(), List.of(jar.toRealPath()), List.of());
        } catch (IOException unavailable) {
            return JarEntryPlan.read(jar);
        }
    }
}

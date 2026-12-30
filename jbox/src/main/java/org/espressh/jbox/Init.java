package org.espressh.jbox;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** PID 1 entry. Kernel services remain in JVK. */
public final class Init {
  private Init() {}

  public static void run(String[] args, JBoxContext ctx) throws Exception {
    if (args.length != 0) throw new IllegalArgumentException("Unsupported init arguments");
    String source = "META-INF/etc/inittab";
    try (InputStream resource = Init.class.getClassLoader().getResourceAsStream(source)) {
      if (resource != null)
        StartupFiles.validateInit(source, new String(resource.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException failure) {
      throw new ShellException(
          ShellException.CONFIG_ERROR, source + ": Cannot read configuration", failure);
    }
    var request =
        LaunchRequests.create(
            "host", List.of("org.espressh.jbox.JBox:esh"), ctx.cwd(), ctx.env(), ctx.classpath());
    ctx.sys().createTerminal(request);
    ctx.sys().awaitShutdown();
  }
}

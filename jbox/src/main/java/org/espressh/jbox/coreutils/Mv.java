package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java NIO {@code mv} utility. Uses {@link Files#move} (never {@code java.io.File#renameTo})
 * with cross-filesystem copy+delete fallback and refuses moving {@code .}, {@code ..}, {@code /},
 * or a directory into itself.
 */
public final class Mv implements Applet<FsContext> {
  public Mv() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, err));
  }

  public static int run(Path cwd, String[] args, PrintStream err) {
    boolean noClobber = false;
    boolean options = true;
    List<String> operands = new ArrayList<>();

    for (String arg : args) {
      CommandScope.check();
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        for (int i = 1; i < arg.length(); i++) {
          char flag = arg.charAt(i);
          switch (flag) {
            case 'f' -> noClobber = false;
            case 'n' -> noClobber = true;
            default -> {
              err.println("mv: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.size() < 2) {
      err.println("mv: missing file operand");
      err.flush();
      return 2;
    }

    String destRaw = operands.get(operands.size() - 1);
    Path dest;
    try {
      dest = CoreutilsIo.resolveOperand(cwd, destRaw);
    } catch (IOException failure) {
      err.println("mv: " + destRaw + ": " + failure.getMessage());
      err.flush();
      return 1;
    }

    boolean destIsDir = Files.isDirectory(dest);
    if (operands.size() > 2 && !destIsDir) {
      err.println("mv: target '" + destRaw + "' is not a directory");
      err.flush();
      return 1;
    }

    int status = 0;
    for (int i = 0; i < operands.size() - 1; i++) {
      CommandScope.check();
      String srcRaw = operands.get(i);
      try {
        Path src = CoreutilsIo.resolveOperand(cwd, srcRaw);
        if (CoreutilsIo.isProtectedDotOrRoot(srcRaw, src)) {
          err.println("mv: cannot move '.' / '..' / root: " + srcRaw);
          err.flush();
          status = 1;
          continue;
        }
        BasicFileAttributes srcAttrs =
            Files.readAttributes(src, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Path target = destIsDir ? dest.resolve(Cp.leafName(src)) : dest;

        if (Cp.samePhysicalLocation(src, target)) {
          err.println("mv: '" + srcRaw + "' and '" + target + "' are the same file");
          err.flush();
          status = 1;
          continue;
        }

        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
          if (noClobber) {
            continue;
          }
          BasicFileAttributes dstAttrs =
              Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
          if (srcAttrs.isDirectory() && !dstAttrs.isDirectory()) {
            err.println("mv: cannot overwrite non-directory '" + target + "' with directory");
            err.flush();
            status = 1;
            continue;
          }
          if (!srcAttrs.isDirectory() && dstAttrs.isDirectory()) {
            err.println("mv: cannot overwrite directory '" + target + "' with non-directory");
            err.flush();
            status = 1;
            continue;
          }
        }

        if (srcAttrs.isDirectory() && Cp.isSubpathOf(target, src)) {
          err.println("mv: cannot move '" + srcRaw + "' to a subdirectory of itself");
          err.flush();
          status = 1;
          continue;
        }

        moveOne(src, srcAttrs, target, noClobber);
      } catch (IOException failure) {
        CommandScope.check();
        err.println("mv: " + srcRaw + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }
    return status;
  }

  private static void moveOne(
      Path src, BasicFileAttributes srcAttrs, Path target, boolean noClobber) throws IOException {
    try {
      if (noClobber) {
        Files.move(src, target);
      } else {
        Files.move(src, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (FileAlreadyExistsException exists) {
      if (!noClobber) throw exists;
    } catch (IOException moveFailure) {
      CommandScope.check();
      Path targetParent = target.toAbsolutePath().normalize().getParent();
      if (targetParent == null || !Files.isDirectory(targetParent)) {
        throw moveFailure;
      }
      // Cross-filesystem fallback: copy preserving metadata, then remove source only on full copy
      // success.
      if (srcAttrs.isDirectory()) {
        ByteArrayOutputStream diagBuf = new ByteArrayOutputStream();
        try (PrintStream diag = new PrintStream(diagBuf, true, StandardCharsets.UTF_8)) {
          int copyRc = Cp.copyTree(src, srcAttrs, target, true, noClobber, true, diag);
          if (copyRc != 0) {
            throw new IOException(diagBuf.toString(StandardCharsets.UTF_8).trim(), moveFailure);
          }
          int rmRc = Rm.run(src.getParent() == null ? src : src.getParent(), new String[] {"-rf", "--", src.toString()}, diag);
          if (rmRc != 0) {
            throw new IOException(diagBuf.toString(StandardCharsets.UTF_8).trim(), moveFailure);
          }
        }
      } else if (srcAttrs.isSymbolicLink()) {
        Cp.copySymlink(src, srcAttrs, target, true, noClobber, true);
        Files.delete(src);
      } else {
        Cp.copyRegularFile(src, srcAttrs, target, true, noClobber, true);
        Files.delete(src);
      }
    }
  }
}

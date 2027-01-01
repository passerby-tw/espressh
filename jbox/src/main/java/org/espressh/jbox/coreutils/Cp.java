package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Pure Java NIO {@code cp} utility. Uses chunked 8 KB stream copies (avoiding {@code
 * ChannelInputStream.transferTo} native probes in EspressoLibs) with cooperative interruption and
 * graceful POSIX metadata preservation when {@code -p} is requested.
 */
public final class Cp implements Applet<FsContext> {
  public Cp() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, err));
  }

  public static int run(Path cwd, String[] args, PrintStream err) {
    boolean recursive = false;
    boolean force = false;
    boolean noClobber = false;
    boolean preserve = false;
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
            case 'r', 'R' -> recursive = true;
            case 'f' -> {
              force = true;
              noClobber = false;
            }
            case 'n' -> {
              noClobber = true;
              force = false;
            }
            case 'p' -> preserve = true;
            default -> {
              err.println("cp: unsupported option: -" + flag);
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
      err.println("cp: missing file operand");
      err.flush();
      return 2;
    }

    String destRaw = operands.get(operands.size() - 1);
    Path dest;
    try {
      dest = CoreutilsIo.resolveOperand(cwd, destRaw);
    } catch (IOException failure) {
      err.println("cp: " + destRaw + ": " + failure.getMessage());
      err.flush();
      return 1;
    }

    boolean destIsDir = Files.isDirectory(dest);
    if (operands.size() > 2 && !destIsDir) {
      err.println("cp: target '" + destRaw + "' is not a directory");
      err.flush();
      return 1;
    }

    int status = 0;
    for (int i = 0; i < operands.size() - 1; i++) {
      CommandScope.check();
      String srcRaw = operands.get(i);
      try {
        Path src = CoreutilsIo.resolveOperand(cwd, srcRaw);
        BasicFileAttributes srcAttrs =
            recursive
                ? Files.readAttributes(src, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                : Files.readAttributes(src, BasicFileAttributes.class);
        Path target = destIsDir ? dest.resolve(leafName(src)) : dest;

        if (isSameEntry(src, srcAttrs, target, recursive)) {
          err.println("cp: '" + srcRaw + "' and '" + target + "' are the same file");
          err.flush();
          status = 1;
          continue;
        }

        if (srcAttrs.isDirectory()) {
          if (!recursive) {
            err.println("cp: -r not specified; omitting directory '" + srcRaw + "'");
            err.flush();
            status = 1;
            continue;
          }
          if (isSubpathOf(target, src)) {
            err.println("cp: cannot copy a directory, '" + srcRaw + "', into itself");
            err.flush();
            status = 1;
            continue;
          }
          status |= copyTree(src, srcAttrs, target, force, noClobber, preserve, err);
        } else if (recursive && srcAttrs.isSymbolicLink()) {
          copySymlink(src, srcAttrs, target, force, noClobber, preserve);
        } else {
          copyRegularFile(src, srcAttrs, target, force, noClobber, preserve);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("cp: " + srcRaw + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }
    return status;
  }

  static int copyTree(
      Path srcDir,
      BasicFileAttributes srcDirAttrs,
      Path targetDir,
      boolean force,
      boolean noClobber,
      boolean preserve,
      PrintStream err)
      throws IOException {
    CommandScope.check();
    int status = 0;
    if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
        err.println("cp: cannot overwrite non-directory '" + targetDir + "' with directory");
        err.flush();
        return 1;
      }
    } else {
      Files.createDirectories(targetDir);
    }

    List<Path> children;
    try (Stream<Path> list = Files.list(srcDir)) {
      children = list.toList();
    }
    for (Path child : children) {
      CommandScope.check();
      Path childTarget = targetDir.resolve(child.getFileName());
      try {
        BasicFileAttributes attrs =
            Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isDirectory()) {
          status |= copyTree(child, attrs, childTarget, force, noClobber, preserve, err);
        } else if (attrs.isSymbolicLink()) {
          copySymlink(child, attrs, childTarget, force, noClobber, preserve);
        } else {
          copyRegularFile(child, attrs, childTarget, force, noClobber, preserve);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("cp: " + child + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    if (preserve) {
      preserveAttributes(srcDir, srcDirAttrs, targetDir);
    }
    return status;
  }

  static void copySymlink(
      Path srcLink,
      BasicFileAttributes srcAttrs,
      Path target,
      boolean force,
      boolean noClobber,
      boolean preserve)
      throws IOException {
    CommandScope.check();
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      if (noClobber) return;
      if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("cannot overwrite directory '" + target + "' with non-directory");
      }
      Files.delete(target);
    }
    Path linkTarget = Files.readSymbolicLink(srcLink);
    Files.createSymbolicLink(target, linkTarget);
    if (preserve) {
      preserveAttributes(srcLink, srcAttrs, target);
    }
  }

  static void copyRegularFile(
      Path src,
      BasicFileAttributes srcAttrs,
      Path target,
      boolean force,
      boolean noClobber,
      boolean preserve)
      throws IOException {
    CommandScope.check();
    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
      if (noClobber) return;
      if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("cannot overwrite directory '" + target + "' with non-directory");
      }
    }

    byte[] buffer = new byte[CoreutilsIo.CHUNK_BYTES];
    try (InputStream in = Files.newInputStream(src)) {
      OutputStream out;
      if (noClobber) {
        out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      } else {
        try {
          out =
              Files.newOutputStream(
                  target,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE);
        } catch (IOException writeBlocked) {
          if (!force || !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw writeBlocked;
          }
          Files.delete(target);
          out =
              Files.newOutputStream(
                  target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
      }
      try (OutputStream dstOut = out) {
        while (true) {
          CommandScope.check();
          int read = in.read(buffer);
          CommandScope.check();
          if (read == -1) break;
          dstOut.write(buffer, 0, read);
        }
      }
    }

    if (preserve) {
      preserveAttributes(src, srcAttrs, target);
    }
  }

  static void preserveAttributes(Path src, BasicFileAttributes srcAttrs, Path target) {
    try {
      Set<String> srcViews = src.getFileSystem().supportedFileAttributeViews();
      Set<String> dstViews = target.getFileSystem().supportedFileAttributeViews();
      if (srcViews.contains("posix") && dstViews.contains("posix") && !srcAttrs.isSymbolicLink()) {
        PosixFileAttributeView srcPosix =
            Files.getFileAttributeView(src, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        PosixFileAttributeView dstPosix =
            Files.getFileAttributeView(
                target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (srcPosix != null && dstPosix != null) {
          dstPosix.setPermissions(srcPosix.readAttributes().permissions());
        }
      }
      if (!srcAttrs.isSymbolicLink()) {
        Files.setLastModifiedTime(target, srcAttrs.lastModifiedTime());
      }
    } catch (IOException ignored) {
      // Best-effort metadata preservation across degraded/non-POSIX filesystems.
    }
  }

  static Path leafName(Path path) throws IOException {
    Path fileName = path.getFileName();
    if (fileName != null
        && !fileName.toString().equals(".")
        && !fileName.toString().equals("..")) {
      return fileName;
    }
    Path normalized = path.toAbsolutePath().normalize().getFileName();
    if (normalized == null) {
      throw new IOException("Cannot determine target entry name for root path: " + path);
    }
    return normalized;
  }

  static boolean isSameEntry(
      Path src, BasicFileAttributes srcAttrs, Path target, boolean noFollowLinks)
      throws IOException {
    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false;
    if (noFollowLinks) {
      BasicFileAttributes dstAttrs =
          Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (srcAttrs.isSymbolicLink() || dstAttrs.isSymbolicLink()) {
        return samePhysicalLocation(src, target);
      }
    }
    try {
      return Files.isSameFile(src, target);
    } catch (IOException brokenLink) {
      return samePhysicalLocation(src, target);
    }
  }

  static boolean samePhysicalLocation(Path a, Path b) throws IOException {
    Path absA = a.toAbsolutePath().normalize();
    Path absB = b.toAbsolutePath().normalize();
    Path parentA = absA.getParent();
    Path parentB = absB.getParent();
    if (parentA == null || parentB == null) return absA.equals(absB);
    if (!Files.exists(parentA) || !Files.exists(parentB)) return absA.equals(absB);
    return parentA.toRealPath().equals(parentB.toRealPath())
        && absA.getFileName().equals(absB.getFileName());
  }

  static boolean isSubpathOf(Path candidateDescendant, Path sourceDir) throws IOException {
    Path realSrc = sourceDir.toRealPath();
    Path cursor = candidateDescendant.toAbsolutePath().normalize();
    List<Path> tail = new ArrayList<>();
    while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
      if (cursor.getFileName() != null) tail.add(cursor.getFileName());
      cursor = cursor.getParent();
    }
    Path resolvedCandidate = (cursor == null) ? candidateDescendant.toAbsolutePath().normalize() : cursor.toRealPath();
    for (int i = tail.size() - 1; i >= 0; i--) {
      resolvedCandidate = resolvedCandidate.resolve(tail.get(i));
    }
    return resolvedCandidate.normalize().startsWith(realSrc);
  }
}

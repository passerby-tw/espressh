package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure Java NIO {@code stat} utility. Inspects {@link BasicFileAttributes} and probes {@code
 * posix}, {@code owner}, and {@code unix} attribute views when supported by the underlying
 * filesystem, degrading gracefully to {@code ?} when unavailable (e.g., non-POSIX platforms or
 * EspressoLibs {@code TruffleFileSystem}).
 */
public final class Stat implements Applet<FsContext> {
  private static final DateTimeFormatter TIME_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx", Locale.ROOT);

  public Stat() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, out, err));
  }

  private record Metadata(
      String operand,
      Path path,
      BasicFileAttributes basic,
      String typeName,
      char typeChar,
      String symbolicPerms,
      String octalPerms,
      String owner,
      String group,
      String links,
      Path symlinkTarget) {}

  public static int run(Path cwd, String[] args, PrintStream out, PrintStream err) {
    boolean dereference = false;
    String customFormat = null;
    boolean options = true;
    List<String> operands = new ArrayList<>();

    for (int i = 0; i < args.length; i++) {
      CommandScope.check();
      String arg = args[i];
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        int pos = 1;
        while (pos < arg.length()) {
          char flag = arg.charAt(pos);
          switch (flag) {
            case 'L' -> {
              dereference = true;
              pos++;
            }
            case 'c' -> {
              if (pos + 1 < arg.length()) {
                customFormat = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                customFormat = args[++i];
                pos = arg.length();
              } else {
                err.println("stat: option requires an argument: -c");
                err.flush();
                return 2;
              }
            }
            default -> {
              err.println("stat: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else {
        operands.add(arg);
      }
    }

    if (operands.isEmpty()) {
      err.println("stat: missing operand");
      err.flush();
      return 2;
    }

    int status = 0;
    LinkOption[] linkOpts =
        dereference ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS};

    for (String operand : operands) {
      CommandScope.check();
      try {
        Path path = CoreutilsIo.resolveOperand(cwd, operand);
        Metadata meta = inspect(operand, path, linkOpts);
        if (customFormat != null) {
          String rendered = renderCustom(meta, customFormat, err);
          if (rendered == null) return 2;
          out.println(rendered);
        } else {
          printDefault(meta, out);
        }
      } catch (IOException failure) {
        CommandScope.check();
        err.println("stat: " + operand + ": " + failure.getMessage());
        err.flush();
        status = 1;
      }
    }

    CommandScope.check();
    out.flush();
    return status;
  }

  private static Metadata inspect(String operand, Path path, LinkOption[] linkOpts)
      throws IOException {
    BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class, linkOpts);
    String typeName;
    char typeChar;
    if (basic.isDirectory()) {
      typeName = "directory";
      typeChar = 'd';
    } else if (basic.isSymbolicLink()) {
      typeName = "symbolic link";
      typeChar = 'l';
    } else if (basic.isRegularFile()) {
      typeName = basic.size() == 0 ? "regular empty file" : "regular file";
      typeChar = '-';
    } else {
      typeName = "other";
      typeChar = '?';
    }

    String perms = "?????????";
    String octal = "?";
    String owner = "?";
    String group = "?";
    String links = "?";

    Set<String> views = path.getFileSystem().supportedFileAttributeViews();
    PosixFileAttributeView posix =
        views.contains("posix")
            ? Files.getFileAttributeView(path, PosixFileAttributeView.class, linkOpts)
            : null;
    if (posix != null) {
      var posixAttrs = posix.readAttributes();
      Set<PosixFilePermission> permSet = posixAttrs.permissions();
      perms = PosixFilePermissions.toString(permSet);
      octal = toOctalMode(permSet);
      owner = posixAttrs.owner().getName();
      group = posixAttrs.group().getName();
    } else if (views.contains("owner")) {
      FileOwnerAttributeView ownerView =
          Files.getFileAttributeView(path, FileOwnerAttributeView.class, linkOpts);
      if (ownerView != null) {
        owner = ownerView.getOwner().getName();
      }
    }

    if (views.contains("unix")) {
      Object nlink = Files.getAttribute(path, "unix:nlink", linkOpts);
      if (nlink != null) {
        links = String.valueOf(nlink);
      }
    }

    Path symlinkTarget = basic.isSymbolicLink() ? Files.readSymbolicLink(path) : null;
    return new Metadata(
        operand,
        path,
        basic,
        typeName,
        typeChar,
        typeChar + perms,
        octal,
        owner,
        group,
        links,
        symlinkTarget);
  }

  private static void printDefault(Metadata meta, PrintStream out) {
    String fileHeader =
        meta.symlinkTarget() != null
            ? meta.operand() + " -> " + meta.symlinkTarget()
            : meta.operand();
    String modified =
        TIME_FORMAT
            .withZone(ZoneId.systemDefault())
            .format(meta.basic().lastModifiedTime().toInstant());
    String accessMode =
        "?".equals(meta.octalPerms())
            ? "(?/" + meta.symbolicPerms() + ")"
            : "(0" + meta.octalPerms() + "/" + meta.symbolicPerms() + ")";
    out.println("  File: " + fileHeader);
    out.println("  Size: " + meta.basic().size() + "  Blocks/Links: " + meta.links() + "  " + meta.typeName());
    out.println(
        "Access: " + accessMode + "  Uid: " + meta.owner() + "  Gid: " + meta.group());
    out.println("Modify: " + modified);
  }

  private static String renderCustom(Metadata meta, String format, PrintStream err) {
    StringBuilder sb = new StringBuilder(format.length() + 32);
    for (int i = 0; i < format.length(); i++) {
      char c = format.charAt(i);
      if (c != '%') {
        sb.append(c);
        continue;
      }
      if (i + 1 >= format.length()) {
        err.println("stat: trailing '%' in format");
        err.flush();
        return null;
      }
      char code = format.charAt(++i);
      switch (code) {
        case '%' -> sb.append('%');
        case 'n' -> sb.append(meta.operand());
        case 'N' ->
            sb.append(
                meta.symlinkTarget() != null
                    ? "'" + meta.operand() + "' -> '" + meta.symlinkTarget() + "'"
                    : "'" + meta.operand() + "'");
        case 's' -> sb.append(meta.basic().size());
        case 'F' -> sb.append(meta.typeName());
        case 'a' -> sb.append(meta.octalPerms());
        case 'A' -> sb.append(meta.symbolicPerms());
        case 'U' -> sb.append(meta.owner());
        case 'G' -> sb.append(meta.group());
        case 'h' -> sb.append(meta.links());
        case 'Y' -> sb.append(meta.basic().lastModifiedTime().toInstant().getEpochSecond());
        case 'y' ->
            sb.append(
                TIME_FORMAT
                    .withZone(ZoneId.systemDefault())
                    .format(meta.basic().lastModifiedTime().toInstant()));
        default -> {
          err.println("stat: unsupported format directive: %" + code);
          err.flush();
          return null;
        }
      }
    }
    return sb.toString();
  }

  private static String toOctalMode(Set<PosixFilePermission> perms) {
    int u =
        (perms.contains(PosixFilePermission.OWNER_READ) ? 4 : 0)
            + (perms.contains(PosixFilePermission.OWNER_WRITE) ? 2 : 0)
            + (perms.contains(PosixFilePermission.OWNER_EXECUTE) ? 1 : 0);
    int g =
        (perms.contains(PosixFilePermission.GROUP_READ) ? 4 : 0)
            + (perms.contains(PosixFilePermission.GROUP_WRITE) ? 2 : 0)
            + (perms.contains(PosixFilePermission.GROUP_EXECUTE) ? 1 : 0);
    int o =
        (perms.contains(PosixFilePermission.OTHERS_READ) ? 4 : 0)
            + (perms.contains(PosixFilePermission.OTHERS_WRITE) ? 2 : 0)
            + (perms.contains(PosixFilePermission.OTHERS_EXECUTE) ? 1 : 0);
    return "" + u + g + o;
  }
}

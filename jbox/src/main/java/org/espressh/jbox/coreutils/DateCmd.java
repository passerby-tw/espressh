package org.espressh.jbox.coreutils;

import org.espressh.jbox.spi.Applet;
import org.espressh.jbox.spi.FsContext;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Pure Java {@code java.time} {@code date} utility. Supports {@code -u} (UTC), {@code -I} /
 * {@code -Iseconds} (ISO-8601), {@code -r <file>} (file modification timestamp), {@code -d
 * @<epochSeconds>}, and {@code +FORMAT} directives.
 */
public final class DateCmd implements Applet<FsContext> {
  private static final DateTimeFormatter DEFAULT_FORMAT =
      DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss zzz yyyy", Locale.ROOT);
  private static final DateTimeFormatter ISO_DATE_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT);
  private static final DateTimeFormatter ISO_SECONDS_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT);

  public DateCmd() {}

  @Override
  public int run(String[] args, FsContext ctx) throws InterruptedException {
    return CoreutilsIo.runWithContext(ctx, (out, err) -> run(ctx.cwd(), args, out, err));
  }

  public static int run(Path cwd, String[] args, PrintStream out, PrintStream err) {
    boolean utc = false;
    String isoMode = null;
    String refFile = null;
    Long epochSeconds = null;
    String formatSpec = null;
    boolean options = true;

    for (int i = 0; i < args.length; i++) {
      CommandScope.check();
      String arg = args[i];
      if (options && arg.equals("--")) {
        options = false;
        continue;
      }
      if (options && arg.startsWith("-") && arg.length() > 1) {
        if (arg.equals("-I") || arg.equals("-Idate")) {
          isoMode = "date";
          continue;
        }
        if (arg.equals("-Iseconds")) {
          isoMode = "seconds";
          continue;
        }
        int pos = 1;
        while (pos < arg.length()) {
          char flag = arg.charAt(pos);
          switch (flag) {
            case 'u' -> {
              utc = true;
              pos++;
            }
            case 'r' -> {
              if (pos + 1 < arg.length()) {
                refFile = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                refFile = args[++i];
                pos = arg.length();
              } else {
                err.println("date: option requires an argument: -r");
                err.flush();
                return 2;
              }
            }
            case 'd' -> {
              String spec;
              if (pos + 1 < arg.length()) {
                spec = arg.substring(pos + 1);
                pos = arg.length();
              } else if (i + 1 < args.length) {
                spec = args[++i];
                pos = arg.length();
              } else {
                err.println("date: option requires an argument: -d");
                err.flush();
                return 2;
              }
              Long parsed = parseDateSpec(spec, err);
              if (parsed == null) return 2;
              epochSeconds = parsed;
            }
            default -> {
              err.println("date: unsupported option: -" + flag);
              err.flush();
              return 2;
            }
          }
        }
      } else if (arg.startsWith("+")) {
        if (formatSpec != null) {
          err.println("date: multiple output formats specified");
          err.flush();
          return 2;
        }
        formatSpec = arg.substring(1);
      } else {
        err.println("date: unsupported operand: " + arg);
        err.flush();
        return 2;
      }
    }

    if (refFile != null && epochSeconds != null) {
      err.println("date: -r and -d cannot be combined");
      err.flush();
      return 2;
    }

    Instant instant;
    if (refFile != null) {
      try {
        Path path = CoreutilsIo.resolveOperand(cwd, refFile);
        instant = Files.getLastModifiedTime(path).toInstant();
      } catch (IOException failure) {
        CommandScope.check();
        err.println("date: " + refFile + ": " + failure.getMessage());
        err.flush();
        return 1;
      }
    } else if (epochSeconds != null) {
      instant = Instant.ofEpochSecond(epochSeconds.longValue());
    } else {
      instant = Instant.now();
    }

    ZoneId zone = utc ? ZoneOffset.UTC : ZoneId.systemDefault();
    ZonedDateTime zdt = instant.atZone(zone);

    String rendered;
    if (formatSpec != null) {
      rendered = renderFormat(zdt, formatSpec, err);
      if (rendered == null) return 2;
    } else if ("date".equals(isoMode)) {
      rendered = ISO_DATE_FORMAT.format(zdt);
    } else if ("seconds".equals(isoMode)) {
      rendered =
          utc
              ? DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'+00:00'", Locale.ROOT)
                  .format(zdt)
              : ISO_SECONDS_FORMAT.format(zdt);
    } else {
      rendered = DEFAULT_FORMAT.format(zdt);
    }

    out.println(rendered);
    out.flush();
    return 0;
  }

  private static Long parseDateSpec(String spec, PrintStream err) {
    String trimmed = spec.trim();
    if (trimmed.startsWith("@") && trimmed.length() > 1) {
      try {
        return Long.parseLong(trimmed.substring(1));
      } catch (NumberFormatException invalid) {
        err.println("date: invalid epoch seconds: " + spec);
        err.flush();
        return null;
      }
    }
    try {
      return Instant.parse(trimmed).getEpochSecond();
    } catch (Exception unsupported) {
      err.println("date: unsupported -d specification (expected @<epoch> or ISO instant): " + spec);
      err.flush();
      return null;
    }
  }

  private static String renderFormat(ZonedDateTime zdt, String spec, PrintStream err) {
    StringBuilder out = new StringBuilder(spec.length() + 16);
    for (int i = 0; i < spec.length(); i++) {
      char c = spec.charAt(i);
      if (c != '%') {
        out.append(c);
        continue;
      }
      if (i + 1 >= spec.length()) {
        err.println("date: trailing '%' in format");
        err.flush();
        return null;
      }
      char code = spec.charAt(++i);
      switch (code) {
        case '%' -> out.append('%');
        case 'n' -> out.append('\n');
        case 't' -> out.append('\t');
        case 'Y' -> appendPadded(out, zdt.getYear(), 4, '0');
        case 'y' -> appendPadded(out, Math.floorMod(zdt.getYear(), 100), 2, '0');
        case 'm' -> appendPadded(out, zdt.getMonthValue(), 2, '0');
        case 'd' -> appendPadded(out, zdt.getDayOfMonth(), 2, '0');
        case 'e' -> appendPadded(out, zdt.getDayOfMonth(), 2, ' ');
        case 'H' -> appendPadded(out, zdt.getHour(), 2, '0');
        case 'I' -> {
          int h12 = zdt.getHour() % 12;
          appendPadded(out, h12 == 0 ? 12 : h12, 2, '0');
        }
        case 'M' -> appendPadded(out, zdt.getMinute(), 2, '0');
        case 'S' -> appendPadded(out, zdt.getSecond(), 2, '0');
        case 'p' -> out.append(zdt.getHour() < 12 ? "AM" : "PM");
        case 'a' -> out.append(DateTimeFormatter.ofPattern("EEE", Locale.ROOT).format(zdt));
        case 'A' -> out.append(DateTimeFormatter.ofPattern("EEEE", Locale.ROOT).format(zdt));
        case 'b', 'h' -> out.append(DateTimeFormatter.ofPattern("MMM", Locale.ROOT).format(zdt));
        case 'B' -> out.append(DateTimeFormatter.ofPattern("MMMM", Locale.ROOT).format(zdt));
        case 'Z' ->
            out.append(
                zdt.getZone().equals(ZoneOffset.UTC)
                    ? "UTC"
                    : DateTimeFormatter.ofPattern("zzz", Locale.ROOT).format(zdt));
        case 'z' -> out.append(DateTimeFormatter.ofPattern("xx", Locale.ROOT).format(zdt));
        case 'F' -> {
          appendPadded(out, zdt.getYear(), 4, '0');
          out.append('-');
          appendPadded(out, zdt.getMonthValue(), 2, '0');
          out.append('-');
          appendPadded(out, zdt.getDayOfMonth(), 2, '0');
        }
        case 'T' -> {
          appendPadded(out, zdt.getHour(), 2, '0');
          out.append(':');
          appendPadded(out, zdt.getMinute(), 2, '0');
          out.append(':');
          appendPadded(out, zdt.getSecond(), 2, '0');
        }
        case 'R' -> {
          appendPadded(out, zdt.getHour(), 2, '0');
          out.append(':');
          appendPadded(out, zdt.getMinute(), 2, '0');
        }
        case 'D' -> {
          appendPadded(out, zdt.getMonthValue(), 2, '0');
          out.append('/');
          appendPadded(out, zdt.getDayOfMonth(), 2, '0');
          out.append('/');
          appendPadded(out, Math.floorMod(zdt.getYear(), 100), 2, '0');
        }
        case 's' -> out.append(zdt.toInstant().getEpochSecond());
        case 'j' -> appendPadded(out, zdt.getDayOfYear(), 3, '0');
        case 'u' -> out.append(zdt.getDayOfWeek().getValue());
        case 'w' -> out.append(zdt.getDayOfWeek().getValue() % 7);
        default -> {
          err.println("date: unsupported format directive: %" + code);
          err.flush();
          return null;
        }
      }
    }
    return out.toString();
  }

  private static void appendPadded(StringBuilder out, int value, int width, char pad) {
    String s = Integer.toString(value);
    for (int i = s.length(); i < width; i++) {
      out.append(pad);
    }
    out.append(s);
  }
}

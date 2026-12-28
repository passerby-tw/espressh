package org.espressh.jbox;

import java.io.PrintStream;
import org.espressh.api.RuntimeSnapshotDto;

final class RuntimeView {
  static void display(RuntimeSnapshotDto snapshot, String current) {
    display(snapshot, current, System.out);
  }

  static void display(RuntimeSnapshotDto snapshot, String current, PrintStream out) {
    out.println(
        "Host JDK: "
            + snapshot.hostVersion()
            + " "
            + snapshot.hostJavaHome());
    out.println(
        "Espresso: " + snapshot.espressoVersion());
    out.println("ID\tVERSION\tVENDOR\tJAVA_HOME\tSELECTION");
    for (var row : snapshot.runtimes()) {
      String id = row.id();
      out.println(
          id
              + "\t"
              + row.version()
              + "\t"
              + row.vendor()
              + "\t"
              + row.javaHome()
              + "\t"
              + (id.equals(current) ? "[current]" : ""));
    }
    out.flush();
  }
}

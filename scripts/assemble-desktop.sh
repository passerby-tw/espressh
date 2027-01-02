#!/usr/bin/env bash
set -euo pipefail

# Post-build desktop assembly script (one-way release order):
# Combines an already-built espressh distribution with an already-built AWTerm distribution
# into share/awterm/ without introducing any Maven dependency from espressh to AWTerm.
#
# Usage:
#   scripts/assemble-desktop.sh <espressh-repo> <awterm-repo> <output-dir>

if [ "$#" -ne 3 ]; then
  echo "Usage: $0 <espressh-repo> <awterm-repo> <output-dir>" >&2
  exit 2
fi

ESPRESSH_REPO="$(cd "$1" && pwd)"
AWTERM_REPO="$(cd "$2" && pwd)"
OUT_DIR="$3"

ESPRESSH_JAR="$ESPRESSH_REPO/runtime/target/espressh.jar"
ESPRESSH_LIB="$ESPRESSH_REPO/runtime/target/lib"
JVK_API_JAR="$(ls "$ESPRESSH_REPO"/jvk-api/target/jvk-api-*.jar 2>/dev/null | grep -vE 'sources|javadoc|tests' | head -n 1 || true)"
AWTERM_JAR="$AWTERM_REPO/target/awterm.jar"
AWTERM_LIB="$AWTERM_REPO/target/lib"

for req in "$ESPRESSH_JAR" "$ESPRESSH_LIB" "$JVK_API_JAR" "$AWTERM_JAR" "$AWTERM_LIB"; do
  if [ -z "$req" ] || [ ! -e "$req" ]; then
    echo "Missing required build artifact: $req" >&2
    exit 1
  fi
done

rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR/lib" "$OUT_DIR/share/awterm/api" "$OUT_DIR/share/awterm/lib"

cp -p "$ESPRESSH_JAR" "$OUT_DIR/espressh.jar"
cp -p "$ESPRESSH_LIB"/*.jar "$OUT_DIR/lib/"

cp -p "$AWTERM_JAR" "$OUT_DIR/share/awterm/awterm.jar"
cp -p "$JVK_API_JAR" "$OUT_DIR/share/awterm/api/jvk-api.jar"
cp -p "$AWTERM_LIB"/*.jar "$OUT_DIR/share/awterm/lib/"

echo "Assembled desktop distribution at: $OUT_DIR"
echo "  Core:   $OUT_DIR/espressh.jar + $(ls "$OUT_DIR/lib"/*.jar | wc -l) lib JARs"
echo "  AWTerm: $OUT_DIR/share/awterm/awterm.jar + api/jvk-api.jar + $(ls "$OUT_DIR/share/awterm/lib"/*.jar | wc -l) lib JARs"

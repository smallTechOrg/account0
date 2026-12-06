#!/usr/bin/env bash
# Regenerates fixtures/gst-pack/gmail/ (P14 fake-Gmail mailboxes) with backend GmailFixtures.java, compiled with plain
# javac against the PDFBox + Jackson jars in the Gradle cache (no build.gradle change, works while other slices are
# mid-edit). Deterministic output: re-running yields byte-identical files.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar() { find "$CACHE/$1" -name "$2-[0-9]*.jar" ! -name '*sources*' 2>/dev/null | sort | tail -1; }
CP=""
for spec in "org.apache.pdfbox pdfbox" "org.apache.pdfbox pdfbox-io" "org.apache.pdfbox fontbox" "commons-logging commons-logging" \
            "com.fasterxml.jackson.core jackson-databind" "com.fasterxml.jackson.core jackson-core" "com.fasterxml.jackson.core jackson-annotations"; do
  set -- $spec
  j="$(jar "$1" "$2")"; [ -n "$j" ] || { echo "missing $1:$2 in the Gradle cache (run ./gradlew build once)" >&2; exit 1; }
  CP="$CP:$j"
done
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
SRC="$ROOT/backend/src/test/java/com/account0/fixtures"
javac -nowarn -d "$OUT" -cp "${CP#:}" "$SRC/GstPackFixtures.java" "$SRC/GmailFixtures.java" 2>&1 | grep -v '^Note:' || true
java -cp "$OUT$CP" com.account0.fixtures.GmailFixtures "$ROOT/fixtures/gst-pack"

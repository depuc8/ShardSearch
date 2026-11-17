#!/usr/bin/env bash
# Downloads the Simple English Wikipedia dump (once) and builds a sharded index.
#   scripts/index-local.sh [SHARDS] [OUT_DIR] [DUMP]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SHARDS="${1:-2}"
OUT="${2:-$ROOT/data/index}"
DUMP="${3:-$ROOT/data/simplewiki-latest-pages-articles.xml.bz2}"
URL="https://dumps.wikimedia.org/simplewiki/latest/simplewiki-latest-pages-articles.xml.bz2"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
mkdir -p "$(dirname "$DUMP")"
[[ -f "$DUMP" ]] || { echo "downloading $URL"; curl -fL -o "$DUMP.part" "$URL" && mv "$DUMP.part" "$DUMP"; }
JAR="$ROOT/ingest/target/shardsearch-indexer.jar"
[[ -f "$JAR" ]] || (cd "$ROOT" && ./mvnw -q package -DskipTests)
rm -rf "$OUT"
"$JAVA" -Xmx"${INDEX_HEAP:-4g}" -jar "$JAR" index --dump "$DUMP" --out "$OUT" --shards "$SHARDS" \
  --threads "${THREADS:-$(nproc)}" --ram-mb "${RAM_MB:-1024}"

#!/bin/sh
# Indexer entrypoint for docker-compose: download simplewiki once, build the index once.
set -eu
SHARDS="${SHARDS:-2}"
DUMP="/data/simplewiki-latest-pages-articles.xml.bz2"
URL="${DUMP_URL:-https://dumps.wikimedia.org/simplewiki/latest/simplewiki-latest-pages-articles.xml.bz2}"
if [ -f "/data/index/shard-$((SHARDS - 1))/MANIFEST" ]; then
  echo "index already built in /data/index"; exit 0
fi
[ -f "$DUMP" ] || { echo "downloading $URL"; curl -fL -o "$DUMP.part" "$URL"; mv "$DUMP.part" "$DUMP"; }
rm -rf /data/index
exec java -jar /app/shardsearch-indexer.jar index --dump "$DUMP" --out /data/index --shards "$SHARDS" \
  --threads "$(nproc)" --ram-mb "${RAM_MB:-1024}"

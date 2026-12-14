# ShardSearch

ShardSearch is a distributed full-text search engine written from scratch in Java 21. It
indexes Wikipedia into immutable, compressed segments. It splits documents across shard
servers, each with replicas, and answers BM25-ranked keyword, boolean and phrase queries
through a broker that queries every shard over gRPC and merges the results. The inverted
index, postings compression, BM25, top-k selection, Block-Max WAND, snippets and the
distribution layer are all implemented here. Lucene appears only in the `bench` module, as
the baseline the engine is measured against.

![Search page](docs/screenshot.png)

*The search page for `solar system` on Simple English Wikipedia, served by 2 shards. A
screenshot, not a GIF: recording the GIF still needs a desktop session.*

## Contents

- [Architecture](#architecture)
- [Running it](#running-it): one command locally, or a cluster on AWS
- [Design choices and trade-offs](#design-choices-and-trade-offs)
- [How correctness is tested](#how-correctness-is-tested)
- [Ranking compared with Lucene](#ranking-compared-with-lucene)
- [Benchmarks](#benchmarks)
- [Data mining with Spark](#data-mining-with-spark)
- [Known limits](#known-limits)
- [Project layout](#project-layout)

## Architecture

```mermaid
flowchart TB
    client["Client / search page<br/>GET /api/search?q=…"] <--> broker
    broker["<b>Broker</b> (Javalin + gRPC clients)<br/>parse + analyse once · global IDF cache<br/>scatter-gather with deadline · merge top k<br/>failover · hedging · fetch phase · result cache"]
    broker -- "query to one replica of each shard" --> s1 & s2 & s3
    s1["Shard 0<br/>2 replicas, same segments<br/>BM25 / WAND top k"]
    s2["Shard 1<br/>2 replicas, same segments"]
    s3["Shard S-1<br/>2 replicas, same segments"]
    dump["Wikipedia XML dump<br/>(simplewiki, then enwiki)"] --> indexer
    indexer["Offline indexer<br/>stream-parse · clean · analyse<br/>route pageId mod S · write segments"] --> s3store
    s3store[("Amazon S3<br/>immutable segment files<br/>one folder per shard")]
    s3store -. "replicas download at startup" .-> s1 & s2 & s3
```

**Offline**, the indexer streams the dump once and routes each article to shard
`pageId mod S` (document partitioning). It builds each shard's index as immutable segment
files, which are uploaded to S3. **Online**, every shard replica opens its segments (from
local disk or S3) and serves gRPC. A query goes through these steps:

1. The broker parses and analyses the query once, with the same analyzer the indexer used.
2. It attaches **global term statistics**, summed over all shards and cached per term, so
   every shard scores like one big index.
3. It sends the query to **one healthy replica of every shard** in parallel, bounded by a
   query deadline. A failed or slow attempt fails over to the other replica.
4. Each shard evaluates the query document-at-a-time over its segments and returns its top k
   as `(id, score, doc handle)`.
5. The broker merges the per-shard top k by `(score desc, global id asc)`. It then
   **fetches titles and snippets for the final k only** (query-then-fetch).
6. If every replica of a shard is down, the response carries `partial: true` and the ids of
   the missing shards, instead of an error.

The object-oriented seams follow the spec. Each interface hides one decision:

| Interface | Implementations | What it hides |
|---|---|---|
| `Analyzer` | `EnglishAnalyzer` | tokenizing, folding, stop words, Porter stemming |
| `Scorer` | `Bm25Scorer`, `TitleScorer`, `TfIdfScorer` | the ranking function |
| `SegmentReader` / `PostingsEnum` | `MemoryIndex`, `DiskSegment` | in-memory buffer vs memory-mapped files |
| `ShardClient` | `GrpcShardClient`, `LocalShardClient` | network vs in-process |

## Running it

Everything needs JDK 21. The Maven wrapper is included.

### Locally, in one command (Docker)

```bash
docker compose up --build        # then open http://localhost:8080/
```

This command does the following:

- The `indexer` service downloads Simple English Wikipedia (about 360 MB) into `./data` and
  builds 2 shards. It only does this once.
- Four shard replicas (2 shards × 2 replicas) start on the same read-only segments.
- The broker starts on port 8080.

Failure drills: `docker compose kill shard1a` causes no failed queries.
`docker compose kill shard1b` turns responses into `partial: true`. The image build was tested
with Podman; the compose file was not run end to end here.

### Locally without Docker (plain JVM processes)

```bash
./mvnw package -DskipTests
scripts/index-local.sh 2                    # download simplewiki once, build 2 shards (~25 s)
scripts/local-cluster.sh up data/index 2    # 2 shards x 2 replicas + broker on :8080
scripts/local-cluster.sh kill-replica 1 0   # SIGKILL one replica: queries keep working
scripts/local-cluster.sh status             # processes + the broker's /api/health
scripts/local-cluster.sh down
```

Single-node mode opens every shard in one process with no gRPC:

```bash
java -jar broker/target/shardsearch-broker.jar --local data/index
```

### API

| Endpoint | What it does |
|---|---|
| `GET /api/search?q=…&k=10&op=or\|and&snippets=true&cache=true&exhaustive=false` | Ranked results. `"phrases"` are allowed; an upper-case `AND`/`OR` in `q` sets the operator. |
| `GET /api/suggest?q=sol` | Title autocomplete |
| `GET /api/health` | Every shard and replica, healthy or not |
| `GET /api/metrics` | HdrHistogram p50, p90, p99 and p99.9, plus query, error, partial and cache-hit counts |

### On AWS (EC2, S3, CloudWatch)

```bash
scripts/aws/cluster.sh index-remote 8     # index enwiki on an EC2 box, upload to S3
SHARDS=8 REPLICAS=2 scripts/aws/cluster.sh up                        # EC2 shards + broker
scripts/aws/cluster.sh status
scripts/aws/cluster.sh down                                          # terminate; keeps the bucket
```

`up` does the following:

- Uploads the jars.
- Creates an IAM role that can read the bucket and put CloudWatch metrics.
- Creates a security group. gRPC is open only inside the group; HTTP and ssh only from your IP.
- Launches `SHARDS × REPLICAS` Amazon Linux 2023 instances. Each downloads its shard from S3 at
  boot (MANIFEST last, CRCs verified) and runs it under systemd.
- Starts the broker with `--cloudwatch-namespace ShardSearch`.
- Waits for `/api/health`.

`bench` runs the HTTP load test from a client instance inside the VPC, and `failure` does the
same while terminating one shard replica's instance halfway; `results` downloads both.

> **Status:** run on AWS (ap-south-2) with Simple English Wikipedia; results are under
> [On AWS](#on-aws). The account was on the AWS Free plan: Free Tier instance types only and
> 8 vCPUs in total, so the cluster had at most 3 shard instances plus the broker and client.
> Full English Wikipedia (the M5 "done when") has not been run yet.

## Design choices and trade-offs

**Document partitioning, not term partitioning.** Each shard holds a complete index for
`pageId mod S` of the documents. Every query visits every shard, but each shard does a small,
independent search, and adding documents just adds shards. Term partitioning (each shard owns
some terms' full postings) was rejected for two reasons:

- A shard holding a common term like "first" serves almost every query and becomes a hotspot.
- A multi-term query has to ship whole postings lists between shards to intersect them.

The cost of document partitioning is fan-out: the slowest shard sets each query's latency
(see the [shard-count benchmark](#benchmarks)).

**Global IDF vs local IDF.** A shard only knows its own document frequencies, so with local
IDF the same document scores differently depending on where it lives. The broker sums
`TermStats` from every shard and sends the sums with the query. The index is immutable while
serving, so each term's global df is fetched once and cached forever, and a warm query pays no
extra round trip. It matters even with random, balanced partitioning. On the 2,000-query log:

| Shards | Top-10 set changes with local IDF | Top-1 changes |
|---|---|---|
| 4 | 35.8% of queries | 6.3% |
| 8 | 47.0% of queries | 8.6% |

With global IDF, 4 shards return bit-identical results to 1 node. That is tested (see below).

**Partial results instead of errors.** If both replicas of a shard are down, the broker still
answers from the other shards, with `partial: true` and `failedShards: [..]`. For search, nine
tenths of the answer within the deadline is more useful than an error page. The flag lets a
client show a warning or retry. Partial responses are never cached.

**Immutable segments (LSM-style).** Documents are buffered in RAM, flushed as write-once
segments, and merged in the background. Because files never change:

- Replication and recovery are file copies (S3 → replica).
- Readers need no locks.
- Caches never go stale.

Every segment has a versioned `segment.meta`, written last and atomically renamed, with each
file's length and CRC32. An index-level `MANIFEST` with its own CRC is the commit point. Deletes
and updates are not supported while serving. The design would add them the usual way: a
tombstone bitset per segment plus a new segment for the new version, applied at merge time.

**Query-then-fetch.** Building a snippet means re-analysing a whole article. When each shard
built snippets for its own top 10, a query did S × 10 of them, and per-shard work barely fell
with more shards. Phase 1 now returns only ids, scores and a `(segment, doc)` handle; the broker
fetches stored fields for the global top k. Replicas hold identical segments, so a handle is
valid on any replica, and the fetch fails over like a search does.

**Failover, health checks and hedging.** Each attempt has a 300 ms per-attempt timeout, after
which the broker fails over to the other replica with whatever time is left; the last
candidate gets all of it. A failed call marks a replica down immediately. A background checker
pings every replica and brings recovered ones back, but only if they report the expected shard
id. Hedged requests (Dean and Barroso, *The Tail at Scale*) are available with `--hedge-ms`.

**Ties are broken by global document id** everywhere: on shards, in the broker merge and in
the oracle. Scores are summed in query-term order. Together, these make results
bit-for-bit deterministic across runs and shard layouts.

### Index format and algorithms

**Analysis.** One `EnglishAnalyzer` is used at index time and at query time. It:

- splits on letter and digit runs,
- folds accents and lowercases,
- strips possessives,
- drops the 33 classic English stop words,
- Porter-stems what remains (`PorterStemmer` follows Porter's reference implementation and is
  tested against his vocabulary).

Stop words still use up a position, so phrase gaps match at index and query time. The
analyzer id is stored in every segment, and a mismatch is rejected.

**Postings.** Doc ids are stored as gaps between neighbours, then variable-byte coded, with the
`freq == 1` case folded into the gap's low bit. Positions go in a separate file, also as vbyte
gaps. Every 128 documents there is a skip entry holding that block's **impacts**: the Pareto
frontier of (tf, doc length) pairs. The postings file is memory-mapped (chunked past 2 GB) and
streamed by `PostingsEnum`; a whole list is never loaded.

**Term dictionary.** A sorted array of terms, kept on the heap, with binary search: O(log V)
per lookup.

**BM25 statistics.** Document frequency per term, each document's length and the total token
count are stored with the segment.

**Query evaluation.** Document-at-a-time:

- **AND** intersects the lists, led by the shortest one; the others `advance()` using the skip
  entries.
- **OR** is an exhaustive union, or **Block-Max WAND**. WAND's pivot uses each term's true max
  score, taken from its impacts. A second check sums the impact bounds of the current 128-doc
  blocks; if they cannot reach the heap threshold, all cursors jump past the block without
  decoding it.

Every candidate goes through a hand-rolled top-k min-heap.

**Title boost.** Title terms are also indexed under `t:`, and the whole analysed title as one
`T:` term. Boosted queries add these as optional clauses, scored by BM25 with `b = 0`, times 2.
Because they are ordinary optional terms, WAND, global IDF and the oracle handle them with no
special cases. With the boost, the top hit for "paris", "solar system" and "world war ii" is the
article itself.

**Complexity.** For a query with m terms:

| Operation | Cost |
|---|---|
| Term lookup | O(log V) |
| AND | O(m · \|shortest list\|) postings visited, plus skips |
| Exhaustive OR | O(Σ\|lists\| · m) |
| Top k | O(n log k) for n scored documents, O(k) memory |
| Broker merge | O(S·k log(S·k)) |
| Indexing | linear in corpus size; merges are linear in segment size |

## How correctness is tested

`./mvnw verify` runs everything. GitHub Actions runs the round-trip and oracle suites as
separate steps on every push (`.github/workflows/ci.yml`).

- **Reference oracle.** `BruteForceSearcher` shares nothing with the index except the analyzer
  and the BM25 formula. For every query it re-analyses every document from raw text, counts tf,
  checks phrases on raw positions and scores. The tests generate Zipf-distributed corpora and
  check that the engine's top k equals the oracle's: same ids, and exactly equal scores
  (`assertEquals(…, 0.0)`). They run **6,300 random AND/OR/phrase/title-boosted queries**, each
  in both exhaustive and WAND mode, over:
  - in-memory segments,
  - multiple segments,
  - on-disk segments,
  - indexes built by `IndexWriter` with background merges.
- **Sharded equals single node.** Four real gRPC shard servers versus one node, on 500 random
  queries: identical ids, scores, titles and snippets with global IDF. Single-phase and
  query-then-fetch responses are also checked to be identical.
- **Encoding round-trips.** 500 property-test cases encode and decode random sorted doc-id
  lists: empty, singleton, dense, gaps up to 2³¹ and mixed magnitudes. There are also
  segment write/read losslessness checks (every posting, freq and position), skip-based
  `advance` vs a linear scan, and impact bounds covering every posting in their block.
- **Segment merge and restart.** Results are identical before and after merging, and after
  reopening the index.
- **Corruption.** A flipped byte (CRC mismatch), a truncated file, a missing meta file and an
  unknown format version are each rejected.
- **Failures** (`FailureTest`, against real gRPC servers):
  - Killing each of the 4 replicas in turn under 8-client load: **0 failed and 0 partial
    queries**.
  - Killing both replicas of a shard: every response is `partial: true` within the deadline;
    none is an error or a hang.
  - A replica with 2 s of injected delay: p99 stays in single-digit milliseconds.
  - A recovered replica is marked healthy again.

## Ranking compared with Lucene

Both engines index the same 286,846 articles with the same analysis chain (standard tokenizer,
possessive filter, ASCII folding, lowercase, the same 33 stop words, Porter) and
BM25(k1 = 1.2, b = 0.75). Results for the 2,000-query log, as OR queries:

- **Mean top-10 overlap: 96.6%**, from 95.5% for common-term queries to 99.1% for rare single
  terms.
- 33.5% of queries have an identical ordered top 10.

The remaining differences come from three places:

1. **Document-length encoding.** Lucene stores each document's length lossily, in one byte
   (`SmallFloat`); ShardSearch keeps exact lengths. Near-ties flip.
2. **Tokenization.** Lucene's `StandardTokenizer` follows Unicode UAX#29 word breaks (for
   example around numbers like `1,000`, `U.S.` and apostrophes). ShardSearch splits on
   letter/digit runs.
3. **Constant factor.** Lucene's BM25 drops the `(k1 + 1)` factor. It does not change order.

Title boost is off for this comparison.

## Benchmarks

**Setup** for everything below:

| | |
|---|---|
| Machine | one laptop: Intel i5-12500H (4 P-cores + 8 E-cores, 16 threads), 16 GB RAM, NVMe |
| JVM | Temurin 21.0.13 |
| Corpus | Simple English Wikipedia dump of 2026-12-02: **286,846 articles**, 319 MB of clean text |
| Query log | 2,000 queries built from the corpus (`bench querylog`): article titles (40%), 2–3 common terms (20%), a title word plus a common word (20%), one rare term (10%), one common term (10%) |
| Latency | recorded with HdrHistogram |
| Commits | measured at `2fb0753` (query types, Lucene) and `e8eee9c` (shards, failure, IDF, indexing); the search code is the same in both. `bench-results/` holds the raw CSVs and summaries |

Shard servers run in one JVM over localhost gRPC, so "shards" here share one CPU. This shows
the algorithmic effects, not the capacity of separate machines. Re-run any experiment with
`java -jar bench/target/shardsearch-bench.jar <experiment> …` and redraw the charts with
`python3 bench/charts.py`.

### Index size

| | Bytes | vs uncompressed |
|---|---|---|
| Raw article text | 318.8 MB | |
| Doc ids + freqs, as 4-byte ints | 169.1 MB | |
| Doc ids + freqs, gap + vbyte | 36.7 MB | **4.6× smaller** |
| Positions, as 4-byte ints | 152.6 MB | |
| Positions, gap + vbyte | 51.0 MB | **3.0× smaller** |
| Whole inverted index (postings, skips/impacts, dictionary, lengths, ids) | 114.1 MB | **35.8% of raw text** |
| Plus the DEFLATE document store for snippets | 273.5 MB | 85.8% of raw text |

Lucene's index without stored text is 94.7 MB.

![Index size](docs/charts/index-size.png)

### Indexing speed

| Threads | Elapsed | Docs/s |
|---|---|---|
| 1 | 61.7 s | 4,649 |
| 2 | 32.5 s | 8,835 |
| 4 | 19.9 s | 14,437 |
| 8 | 16.4 s | 17,500 |
| 16 | 17.7 s | 16,186 |

The speed-up levels off at 8 threads. Three things limit it:

1. The CPU has only 4 performance cores (8 threads); the efficiency cores add little.
2. Some work is serial. The final force-merge takes 3–6 s. One thread parses the XML, which
   alone takes 5.7 s (`ingest stats --raw`), while cleaning the wikitext is the single most
   expensive step (35 s of CPU), so cleaning runs on the worker threads.
3. More threads mean more, smaller flushes and therefore more merge work (16 threads: 3 merges
   vs 1).

Lucene with the same 8-thread setup took 14.7 s.

![Indexing](docs/charts/indexing.png)

### Query type, and Block-Max WAND

Single node, single thread, top 10, no snippets:

| Queries | Mode | p50 | p99 | Docs fully scored |
|---|---|---|---|---|
| All, AND | | 0.05 ms | 1.03 ms | 3,373 |
| All, OR | exhaustive | 0.25 ms | 2.36 ms | 21,961 |
| All, OR | **Block-Max WAND** | **0.12 ms** | **2.19 ms** | **1,957** |
| 1 rare term | | ≈0.00 ms | 0.01 ms | 6 |
| 1 common term, OR | exhaustive | 0.24 ms | 0.92 ms | 23,854 |
| 1 common term, OR | WAND | 0.11 ms | 0.23 ms | 3,864 |
| 2–3 common terms, OR | exhaustive | 1.02 ms | 3.24 ms | 53,472 |
| 2–3 common terms, OR | WAND | 1.30 ms | 2.71 ms | 4,079 |

What this shows:

- **Common terms dominate cost.** A rare term touches 6 postings; 2–3 common terms touch
  more than 50,000.
- **AND is cheaper than OR.** The shortest list leads, and the others skip.
- **WAND fully scores 11× fewer documents** and halves median latency overall.

For 2–3 common terms, WAND is still slower at the median (1.30 vs 1.02 ms). All terms have
similar bounds, so pivoting and block checks cost more than they save on a corpus this
small, even though p99 improves.

The first WAND version is worth recording. It used a term-wide bound: max tf paired with the
shortest document. That version scored 3.5× fewer documents but was *no faster*. Storing
per-block impacts (segment format v2) made the bounds exact.

![Query types](docs/charts/query-types.png)
![WAND](docs/charts/wand.png)

### Shard count

The same corpus split into 1, 2, 4 and 8 shards, run through the broker with global IDF,
query-then-fetch and snippets:

| Shards | Avg shard work | Avg slowest shard | p50 (1 client) | p99 (1 client) | QPS (8 clients) |
|---|---|---|---|---|---|
| 1 | 0.62 ms | 0.62 ms | 2.05 ms | 7.28 ms | 4,835 |
| 2 | 0.44 ms | 0.48 ms | 1.64 ms | 5.62 ms | 5,025 |
| 4 | 0.18 ms | 0.22 ms | 0.75 ms | 2.66 ms | 4,080 |
| 8 | 0.11 ms | 0.15 ms | 0.73 ms | 2.76 ms | 3,106 |

**Each shard's work falls almost linearly, but the slowest shard sets the pace.** At 8 shards
the slowest shard takes 1.36× the average, versus 1.0× at 1 shard. Latency stops improving
after 4 shards: fixed per-shard costs (gRPC, fan-out) and the tail of S parallel calls eat the
gain.

Throughput at 8 clients *drops* as shards are added. Here all shards share one 16-thread CPU,
so more shards means more overhead for the same total work. On separate machines each shard
would bring its own CPU. Hedged requests target exactly this tail, at the cost of extra load.

(The S = 1 p50 includes JIT warm-up from running first.)

![Shard work](docs/charts/shards-work.png)
![Shard latency](docs/charts/shards-latency.png)

### Failure: kill one replica under load

Setup: 2 shards × 2 replicas, 8 closed-loop clients for 20 s. Shard 0's first replica is
killed at t = 10 s.

**Result: 0 failed and 0 partial queries out of 90,737.** p99 per 250 ms window:

| Window | p99 |
|---|---|
| Before the kill (average) | 4.38 ms |
| Worst window at the kill | 6.83 ms |
| After, with 1 replica left (average) | 4.35 ms |

In-flight calls to the dead replica fail with `UNAVAILABLE` and are retried on the survivor
within the same query deadline. The health checker then routes around the dead replica.

With 10 ms hedging: 0 failed out of 90,207 queries, and the worst window was 6.46 ms.

![Failure](docs/charts/failure.png)

### On AWS

The cluster script was run on EC2 in ap-south-2 (Hyderabad):

| | |
|---|---|
| Corpus | simplewiki, 286,846 articles, loaded by every replica from S3 at boot |
| Shard instances | `m7i-flex.large` (2 vCPU, 8 GB), 2 GB heap |
| Broker | `c7i-flex.large` (2 vCPU, 4 GB) |
| Load client | `m7i-flex.large` in the same VPC, closed-loop HTTP (`bench http-load`), 15 s warm-up, cache off |
| Commit | `611bd72` |

The cluster was healthy 31 s after the instances started, and CloudWatch received all nine
broker metrics.

**2 shards × 1 replica** (60 s per row; 0 errors and 0 partial results in every row):

| Clients | p50 | p99 | Queries/s |
|---|---|---|---|
| 1 | 4.2 ms | 8.5 ms | 226 |
| 8 | 4.5 ms | 11.5 ms | 1,641 |
| 32 | 12.6 ms | 28.1 ms | 2,391 |

**Failure drill, 1 shard × 2 replicas**: 16 clients for 120 s, with one replica's EC2 instance
terminated at about t = 62 s. **0 errors and 0 partial results out of 234,129 queries.** p99
per second averaged 18.4 ms before the kill and 27.9 ms after. The worst single query took
67 ms. Throughput fell from about 2,600 to 1,350 queries/s, because one replica was now
serving everything.

Raw results are in `bench-results/aws/`.

### Baseline: single node vs Lucene 9.12

Same documents and analysis, single thread, top 10, no stored-field fetch:

| Queries | ShardSearch p50 / p99 | Lucene p50 / p99 |
|---|---|---|
| AND | 0.06 / 1.29 ms | 0.03 / 0.59 ms |
| OR | 0.13 / 2.38 ms | 0.07 / 0.80 ms |

**Lucene is about 2–3× faster.** The main reasons:

- Lucene decodes postings 128 at a time with bit-packed SIMD-friendly codecs (PFOR) instead
  of byte-at-a-time vbyte.
- Lucene's impacts are multi-level, and its Block-Max WAND/MaxScore implementations are tuned
  per clause count.
- Lucene keeps norms as one byte per document, which is more cache-friendly.
- Lucene has years of JIT-friendly micro-optimisation, such as bulk scorers and avoiding
  virtual calls in inner loops.

ShardSearch reads mmapped bytes one at a time through a `ByteBuffer`.

![Lucene](docs/charts/lucene.png)

## Data mining with Spark

`mining/corpus_mining.py` is a PySpark job over the JSONL that `ingest extract … --links`
writes. It computes:

- term document and collection frequencies, the Zipf slope and hapax legomena,
- the document-length distribution,
- the article link graph, with in-degree and **PageRank** (power iteration with
  dangling-mass redistribution).

```bash
java -cp ingest/target/shardsearch-indexer.jar io.shardsearch.ingest.IngestMain \
     extract data/simplewiki-latest-pages-articles.xml.bz2 data/simplewiki.jsonl.gz --links
spark-submit mining/corpus_mining.py data/simplewiki.jsonl.gz docs/results/mining
```

Results from Spark 4.0.1 in `local[*]` mode on the laptop (49 s), in
[`docs/results/mining/`](docs/results/mining/summary.txt):

- **Vocabulary.** 38.4M token occurrences over 888K distinct terms; 54.5% of terms occur
  exactly once.
- **Zipf's law.** The rank/frequency slope is −1.10 (Zipf's law predicts about −1).
- **Document length.** p50 / p90 / p99 = 77 / 356 / 1,549 tokens. This long tail is why BM25's
  length normalisation matters.
- **Link graph.** 3.94M distinct links, 66.7% of which resolve to an article.
- **Most linked-to and highest PageRank:** United States, France, Germany, the United Kingdom.

## Known limits

- **No live updates.** The index is built offline and is immutable while serving; new
  documents mean a new index. See the design note on tombstones above for how deletes would
  work.
- **Keyword search only.** There is no learned or vector ranking, and no synonyms or other
  languages; the analyzer is English only.
- **No full English Wikipedia numbers yet.** All measurements are from simplewiki on one
  laptop. Shard counts above 1 were measured with every shard sharing one CPU.
- **Postings decoding is byte-at-a-time vbyte.** Block bit-packing (PFOR) would close much of
  the gap to Lucene.
- **Shard membership is static.** It comes from the broker's `--shards` list; there is no
  rebalancing when nodes join and no autoscaling. Both are stretch goals not done.
- **Autocomplete ranks by article length.** A half-typed word only matches if its stem is a
  prefix of the full word's stem.

## Project layout

| Module | Contents |
|---|---|
| `analysis` | `Analyzer`, `EnglishAnalyzer`, `PorterStemmer`, stop words |
| `ingest` | `WikiDumpReader` (StAX, bz2/gz, streaming), `WikiTextCleaner`, the offline `Indexer` CLI |
| `index` | `MemoryIndex` buffer, segment format v2, `SegmentWriter`, `DiskSegment` / `DiskPostingsEnum` (mmap, skips, impacts), `SegmentMerger`, `IndexWriter`, `IndexManifest` |
| `search` | `QueryParser`, `Bm25Scorer` / `TitleScorer`, `IndexSearcher` (AND, OR, Block-Max WAND, phrases), `TopKCollector`, `SnippetGenerator`, `TitleSuggester`, `BruteForceSearcher` oracle |
| `proto` | gRPC contract: Search, TermStats, Fetch, Suggest, Health |
| `shard` | `ShardSearchService`, the gRPC server, `S3SegmentStore`, `FaultInjector` |
| `broker` | `Broker` (scatter-gather, global IDF, merge, fetch, cache), `ReplicaSet` (failover, hedging), `HealthChecker`, Javalin REST + search page, `CloudWatchReporter` |
| `bench` | query log, experiments, `LuceneBaseline`, `charts.py` |
| `mining` | the PySpark corpus-mining job |
| `scripts` | local index and cluster scripts, Docker entrypoint, AWS cluster script |

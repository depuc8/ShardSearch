#!/usr/bin/env python3
"""Spark job that mines the Wikipedia corpus at scale (stretch goal).

Input: the JSONL written by `ingest extract <dump> <out.jsonl.gz> --links`
       (one {"id", "title", "text", "links"} object per article).
Output (in OUT_DIR): summary.txt plus CSVs:
  top_terms.csv       most frequent terms by document frequency, with collection frequency
  zipf.csv            rank / frequency points for the Zipf plot
  doc_lengths.csv     document-length histogram (tokens)
  top_inlinks.csv     most-linked-to articles (in-degree of the link graph)
  pagerank.csv        top articles by PageRank over the internal link graph

usage: spark-submit mining/corpus_mining.py simplewiki.jsonl.gz out/ [--pagerank-iters 10]
   or: python3 mining/corpus_mining.py ...   (with pyspark installed; runs in local[*] mode)
"""
import argparse
import math
import re
import time
from pathlib import Path

from pyspark.sql import SparkSession, Window
from pyspark.sql import functions as F

# The same 33 stop words as the engine's analyzer.
STOP = {"a", "an", "and", "are", "as", "at", "be", "but", "by", "for", "if", "in", "into", "is", "it", "no",
        "not", "of", "on", "or", "such", "that", "the", "their", "then", "there", "these", "they", "this",
        "to", "was", "will", "with"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("input")
    ap.add_argument("out")
    ap.add_argument("--pagerank-iters", type=int, default=10)
    ap.add_argument("--damping", type=float, default=0.85)
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    spark = (SparkSession.builder.appName("shardsearch-corpus-mining")
             .config("spark.sql.shuffle.partitions", "64")
             .config("spark.driver.memory", "6g")
             .getOrCreate())
    spark.sparkContext.setLogLevel("WARN")
    t0 = time.time()
    docs = spark.read.json(args.input).select("id", "title", "text", "links").repartition(64).cache()
    n_docs = docs.count()

    # ---- term statistics: tokenise like the engine (letter/digit runs, lowercase, stop words)
    stop = F.array(*[F.lit(w) for w in sorted(STOP)])
    tokens = (docs.select("id", F.split(F.lower(F.concat_ws("\n", "title", "text")), r"[^\p{L}\p{N}]+").alias("toks"))
              .select("id", F.array_except(F.filter("toks", lambda t: (F.length(t) > 0) & (F.length(t) <= 40)), stop)
                      .alias("toks"), F.size(F.filter("toks", lambda t: (F.length(t) > 0) & (F.length(t) <= 40))).alias("raw_len")))
    # array_except removes duplicates too, so it yields the distinct non-stop terms per doc (for df);
    # collection frequency needs every occurrence:
    occ = (docs.select("id", F.explode(F.split(F.lower(F.concat_ws("\n", "title", "text")), r"[^\p{L}\p{N}]+")).alias("t"))
           .where((F.length("t") > 0) & (F.length("t") <= 40) & ~F.col("t").isin(*STOP)))
    cf = occ.groupBy("t").count().withColumnRenamed("count", "cf")
    df = tokens.select(F.explode("toks").alias("t")).groupBy("t").count().withColumnRenamed("count", "df")
    stats = df.join(cf, "t").cache()
    vocab = stats.count()
    total_tokens = occ.count()
    top = stats.orderBy(F.desc("df"), "t").limit(100).toPandas()
    top.to_csv(out / "top_terms.csv", index=False)

    # Zipf: log(cf) vs log(rank), least-squares slope over ranks 10..10,000
    ranked = stats.select("t", "cf").withColumn("rank", F.row_number().over(Window.orderBy(F.desc("cf"), "t")))
    zipf = ranked.where(F.col("rank") <= 100000).select("rank", "cf").toPandas()
    pts = zipf[(zipf["rank"] >= 10) & (zipf["rank"] <= 10000)]
    xs = [math.log(r) for r in pts["rank"]]
    ys = [math.log(c) for c in pts["cf"]]
    mx, my = sum(xs) / len(xs), sum(ys) / len(ys)
    slope = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / sum((x - mx) ** 2 for x in xs)
    zipf[zipf["rank"].isin([1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000])] \
        .to_csv(out / "zipf.csv", index=False)
    hapax = stats.where(F.col("cf") == 1).count()

    # ---- document lengths
    lens = tokens.select(F.col("raw_len").alias("len")).cache()
    q = lens.approxQuantile("len", [0.5, 0.9, 0.99], 0.001)
    hist = (lens.select(F.least(F.floor(F.col("len") / 100) * 100, F.lit(5000)).alias("bucket"))
            .groupBy("bucket").count().orderBy("bucket").toPandas())
    hist.to_csv(out / "doc_lengths.csv", index=False)

    # ---- link graph: keep links that resolve to an article in the corpus
    titles = docs.select(F.col("id").alias("dst"), F.col("title").alias("dst_title"))
    raw_edges = docs.select(F.col("id").alias("src"), F.explode("links").alias("dst_title")).distinct()
    edges = raw_edges.join(titles, "dst_title").select("src", "dst").where(F.col("src") != F.col("dst")).distinct().cache()
    n_edges_raw = raw_edges.count()
    n_edges = edges.count()
    indeg = edges.groupBy("dst").count().withColumnRenamed("count", "inlinks")
    top_in = (indeg.join(titles, "dst").orderBy(F.desc("inlinks"), "dst").limit(50)
              .select(F.col("dst").alias("id"), "dst_title", "inlinks").toPandas())
    top_in.to_csv(out / "top_inlinks.csv", index=False)

    # ---- PageRank (power iteration with dangling-mass redistribution)
    outdeg = edges.groupBy("src").count().withColumnRenamed("count", "outdeg")
    nodes = docs.select(F.col("id").alias("node"))
    d = args.damping
    ranks = nodes.withColumn("pr", F.lit(1.0 / n_docs))
    for _ in range(args.pagerank_iters):
        contrib = (edges.join(outdeg, "src").join(ranks.withColumnRenamed("node", "src"), "src")
                   .select(F.col("dst").alias("node"), (F.col("pr") / F.col("outdeg")).alias("c")))
        dangling = (ranks.join(outdeg.withColumnRenamed("src", "node"), "node", "left_anti")
                    .agg(F.sum("pr")).first()[0] or 0.0)
        summed = contrib.groupBy("node").agg(F.sum("c").alias("s"))
        ranks = (nodes.join(summed, "node", "left").fillna(0.0, ["s"])
                 .select("node", ((1 - d) / n_docs + d * (F.col("s") + dangling / n_docs)).alias("pr"))
                 .localCheckpoint())
    top_pr = (ranks.join(titles.withColumnRenamed("dst", "node"), "node").orderBy(F.desc("pr"))
              .limit(50).toPandas())
    top_pr.to_csv(out / "pagerank.csv", index=False)

    secs = time.time() - t0
    lines = [
        f"articles:                {n_docs:,}",
        f"token occurrences:       {total_tokens:,} (stop words removed, unstemmed)",
        f"vocabulary:              {vocab:,} distinct terms; {hapax:,} occur once ({100 * hapax / vocab:.1f}%)",
        f"Zipf slope (ranks 10-10k): {slope:.3f} (Zipf's law predicts about -1)",
        f"doc length p50/p90/p99:  {q[0]:.0f} / {q[1]:.0f} / {q[2]:.0f} tokens",
        f"link graph:              {n_edges_raw:,} distinct links, {n_edges:,} resolve to articles "
        f"({100 * n_edges / max(1, n_edges_raw):.1f}%)",
        f"top terms by df:         " + ", ".join(f"{r.t} ({r.df:,})" for r in top.head(10).itertuples()),
        f"most linked-to:          " + ", ".join(f"{r.dst_title} ({r.inlinks:,})" for r in top_in.head(8).itertuples()),
        f"top PageRank:            " + ", ".join(f"{r.dst_title}" for r in top_pr.head(8).itertuples()),
        f"spark:                   {spark.version}, master {spark.sparkContext.master}, {secs:.0f} s",
    ]
    (out / "summary.txt").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))
    spark.stop()


if __name__ == "__main__":
    main()

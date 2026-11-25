#!/usr/bin/env python3
"""Turns bench-results/*.csv into the PNG charts used by the README (docs/charts/).

usage: python3 bench/charts.py [bench-results] [docs/charts]     (needs matplotlib)
"""
import csv
import re
import sys
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402

RES = Path(sys.argv[1] if len(sys.argv) > 1 else "bench-results")
OUT = Path(sys.argv[2] if len(sys.argv) > 2 else "docs/charts")
OUT.mkdir(parents=True, exist_ok=True)

# Categorical slots in fixed order (validated palette), text inks, recessive grid.
BLUE, ORANGE, AQUA, YELLOW = "#257de0", "#f47230", "#00b894", "#f2a600"
TEXT, MUTED, GRID = "#191919", "#666666", "#e6e6e6"

plt.rcParams.update({
    "font.size": 10, "axes.edgecolor": GRID, "axes.labelcolor": MUTED, "xtick.color": MUTED,
    "ytick.color": MUTED, "axes.grid": True, "grid.color": GRID, "grid.linewidth": 0.8,
    "axes.axisbelow": True, "axes.spines.top": False, "axes.spines.right": False,
    "axes.titlesize": 12, "axes.titleweight": "bold", "axes.titlecolor": TEXT, "axes.titlelocation": "left",
    "legend.frameon": False, "figure.dpi": 150, "savefig.bbox": "tight",
})


def rows(name):
    with open(RES / name) as f:
        return list(csv.DictReader(f))


def save(fig, name, note):
    fig.text(0.01, -0.02, note, fontsize=8, color=MUTED, ha="left", va="top")
    fig.savefig(OUT / name)
    plt.close(fig)
    print("wrote", OUT / name)



# 1. index size ----------------------------------------------------------------------------
txt = (RES / "index-size.txt").read_text()
num = lambda label: int(re.search(label + r"\s+([\d,]+)", txt).group(1).replace(",", ""))
raw = num("raw text:")
unc = num("docs\\+freqs uncompressed:") + num("positions uncompressed:")
vb = num("docs\\+freqs gap\\+vbyte:") + num("positions gap\\+vbyte:")
fig, ax = plt.subplots(figsize=(7, 2.6))
labels = ["Raw article text", "Postings, uncompressed\n(4-byte ints)", "Postings, gap + vbyte"]
vals = [raw / 1e6, unc / 1e6, vb / 1e6]
bars = ax.barh(labels, vals, color=[GRID, ORANGE, BLUE], height=0.6)
bars[0].set_color("#b8b8b8")
for b, v in zip(bars, vals):
    ax.text(v + 4, b.get_y() + b.get_height() / 2, f"{v:,.0f} MB", va="center", color=TEXT)
ax.invert_yaxis()
ax.set_xlabel("MB")
ax.set_xlim(0, max(vals) * 1.2)
ax.grid(axis="y", visible=False)
ax.set_title(f"Gap + variable-byte coding shrinks postings {unc / vb:.1f}x")
save(fig, "index-size.png", "simplewiki, 286,846 articles; postings = doc ids + term freqs + positions")

# 2. indexing threads ---------------------------------------------------------------------
r = rows("indexing.csv")
t = [int(x["threads"]) for x in r]
dps = [float(x["docs_per_s"]) / 1000 for x in r]
fig, ax = plt.subplots(figsize=(6, 3.2))
ax.plot(t, dps, color=BLUE, lw=2, marker="o", ms=6)
ax.plot(t, [dps[0] * x for x in t], color=MUTED, lw=1, ls=":", label="linear speed-up")
for x, y in zip(t, dps):
    ax.annotate(f"{y:.1f}k", (x, y), textcoords="offset points", xytext=(0, 8), ha="center", color=TEXT, fontsize=9)
ax.set_ylim(0, max(dps) * 1.35)
ax.set_xticks(t)
ax.set_xlabel("indexing threads")
ax.set_ylabel("thousand docs / s")
ax.legend(loc="lower right")
ax.set_title("Indexing speed-up levels off at 8 threads")
save(fig, "indexing.png", "i5-12500H (4 P-cores + 8 E-cores, 16 threads); one XML parser thread; final force-merge is serial")

# 3. shards -------------------------------------------------------------------------------
r = [x for x in rows("shards.csv") if x["mode"] == "1-client"]
s = [int(x["shards"]) for x in r]
work = [float(x["avg_shard_ms"]) for x in r]
slow = [float(x["avg_slowest_shard_ms"]) for x in r]
fig, ax = plt.subplots(figsize=(6, 3.2))
ax.plot(s, work, color=BLUE, lw=2, marker="o", ms=6, label="average shard")
ax.plot(s, slow, color=ORANGE, lw=2, marker="o", ms=6, label="slowest shard")
ax.annotate("average shard", (s[-1], work[-1]), textcoords="offset points", xytext=(8, -4), color=TEXT, fontsize=9)
ax.annotate("slowest shard", (s[-1], slow[-1]), textcoords="offset points", xytext=(8, 2), color=TEXT, fontsize=9)
ax.set_xticks(s)
ax.set_xlim(0.5, s[-1] * 1.35)
ax.set_ylim(0, max(work + slow) * 1.15)
ax.set_xlabel("shards (same corpus)")
ax.set_ylabel("ms per query")
ax.legend(loc="upper right")
ax.set_title("Each shard does less, but the slowest one sets the pace")
save(fig, "shards-work.png", "in-shard search time per query, mean over 2,000 queries; query-then-fetch")

r = rows("shards.csv")
fig, ax = plt.subplots(figsize=(6, 3.2))
one = [x for x in r if x["mode"] == "1-client"]
ax.plot(s, [float(x["p50_ms"]) for x in one], color=BLUE, lw=2, marker="o", ms=6, label="p50")
ax.plot(s, [float(x["p99_ms"]) for x in one], color=ORANGE, lw=2, marker="o", ms=6, label="p99")
for lab, key, col in (("p50", "p50_ms", BLUE), ("p99", "p99_ms", ORANGE)):
    ax.annotate(lab, (s[-1], float(one[-1][key])), textcoords="offset points", xytext=(8, -3), color=TEXT, fontsize=9)
ax.set_xticks(s)
ax.set_xlim(0.5, s[-1] * 1.3)
ax.set_ylim(0, max(float(x["p99_ms"]) for x in one) * 1.2)
ax.set_xlabel("shards")
ax.set_ylabel("ms, end to end at the broker")
ax.legend(loc="upper right")
ax.set_title("Query latency vs shard count (1 client)")
save(fig, "shards-latency.png", "all shards on one 16-thread laptop over localhost gRPC; includes fetch phase and snippets")

# 4. query types / WAND --------------------------------------------------------------------
r = rows("query-types.csv")
cats = ["rare1", "title", "mixed", "common1", "common", "ALL"]
names = {"rare1": "1 rare term", "title": "article title", "mixed": "title word\n+ common", "common1": "1 common\nterm",
         "common": "2-3 common\nterms", "ALL": "all queries"}
series = [("AND", "EXHAUSTIVE", "AND", AQUA), ("OR", "EXHAUSTIVE", "OR, exhaustive", ORANGE), ("OR", "WAND", "OR, Block-Max WAND", BLUE)]
fig, ax = plt.subplots(figsize=(8, 3.4))
w = 0.26
for i, (op, mode, lab, col) in enumerate(series):
    v = [float(next(x for x in r if x["category"] == c and x["op"] == op and x["mode"] == mode)["mean_ms"]) for c in cats]
    ax.bar([j + (i - 1) * (w + 0.02) for j in range(len(cats))], v, width=w, color=col, label=lab)
ax.set_xticks(range(len(cats)), [names[c] for c in cats])
ax.set_ylabel("mean ms per query")
ax.grid(axis="x", visible=False)
ax.legend(loc="upper left")
ax.set_title("Common terms dominate cost; AND is cheaper than OR")
save(fig, "query-types.png", "single node, single thread, top 10, no snippets; 2,000-query log from the corpus")

fig, ax = plt.subplots(figsize=(8, 3.4))
for i, (op, mode, lab, col) in enumerate(series[1:]):
    v = [float(next(x for x in r if x["category"] == c and x["op"] == op and x["mode"] == mode)["avg_docs_scored"]) for c in cats]
    ax.bar([j + (i - 0.5) * (w + 0.02) for j in range(len(cats))], v, width=w, color=col, label=lab)
ax.set_yscale("log")
ax.set_xticks(range(len(cats)), [names[c] for c in cats])
ax.set_ylabel("documents fully scored (log)")
ax.grid(axis="x", visible=False)
ax.legend(loc="upper left")
ex = float(next(x for x in r if x["category"] == "ALL" and x["mode"] == "EXHAUSTIVE" and x["op"] == "OR")["avg_docs_scored"])
wa = float(next(x for x in r if x["category"] == "ALL" and x["mode"] == "WAND")["avg_docs_scored"])
ax.set_title(f"Block-Max WAND scores {ex / wa:.0f}x fewer documents for top 10")
save(fig, "wand.png", "OR queries, single node; average per query")

# 5. failure ---------------------------------------------------------------------------------
r = rows("failure.csv")
tt = [int(x["t_ms"]) / 1000 for x in r]
fig, ax = plt.subplots(figsize=(8, 3.2))
ax.plot(tt, [float(x["p99_ms"]) for x in r], color=BLUE, lw=2, label="p99 per 250 ms window")
ax.plot(tt, [float(x["p50_ms"]) for x in r], color=AQUA, lw=2, label="p50 per 250 ms window")
ax.axvline(10, color=MUTED, lw=1, ls="--")
ax.annotate("replica killed", (10, ax.get_ylim()[1] * 0.92), xytext=(6, 0), textcoords="offset points", color=TEXT, fontsize=9)
failed = sum(int(x["failed"]) for x in r)
queries = sum(int(x["queries"]) for x in r)
ax.set_xlabel("seconds")
ax.set_ylabel("ms")
ax.set_ylim(0, None)
ax.legend(loc="upper left")
ax.set_title(f"Killing a replica under load: {failed} failed of {queries:,} queries")
save(fig, "failure.png", "2 shards x 2 replicas, 8 closed-loop clients; shard 0 replica 0 SIGKILL-equivalent at t=10 s")

# 6. Lucene -------------------------------------------------------------------------------
r = rows("lucene.csv")
fig, ax = plt.subplots(figsize=(6, 3.2))
groups = [("AND", "p50_ms"), ("AND", "p99_ms"), ("OR", "p50_ms"), ("OR", "p99_ms")]
for i, (eng, col, lab) in enumerate([("shardsearch", BLUE, "ShardSearch"), ("lucene", ORANGE, "Lucene 9.12")]):
    v = [float(next(x for x in r if x["engine"] == eng and x["op"] == op)[k]) for op, k in groups]
    bars = ax.bar([j + (i - 0.5) * 0.4 for j in range(len(groups))], v, width=0.38, color=col, label=lab)
    for b, val in zip(bars, v):
        ax.text(b.get_x() + b.get_width() / 2, val + 0.03, f"{val:.2f}", ha="center", fontsize=8, color=TEXT)
ax.set_xticks(range(len(groups)), [f"{op} {k[:3]}" for op, k in groups])
ax.set_ylabel("ms per query")
ax.grid(axis="x", visible=False)
ax.legend(loc="upper left")
ax.set_title("Single node vs Lucene: Lucene is 2-3x faster")
save(fig, "lucene.png", "same 286,846 docs, mirrored analysis, BM25(1.2, 0.75), single thread, top 10")

#!/usr/bin/env python3
"""Build assets/bigrams.tsv: corpus bigram scores for Viterbi decoding.

Two sources merged (max score wins), capped PMI 0..4, output
prev<TAB>next<TAB>score*100:

1. libchewing-data chewing_v4 real-corpus bigram (CC BY 4.0, see
   NOTICE.md). Pass the chewing-v4.tsv path as argv[1]; obtain it from
   0c-ime-data release bigram-20261019 (SHA-256 pinned in NOTICE.md).
   Only pairs whose words both exist in the bundled lexicon are kept;
   P(next|prev) is converted to capped PMI against lexicon unigram
   frequencies. Per-prev cap 40, total cap 300k.
2. Lexicon-derived pairs (multi-char entries split into dictionary
   words), as before; no external data.

Eval (eval/sentences.txt, 481 sentences): derived-only 47.2% top-1,
merged with chewing_v4 at decoder weight 1.0 -> 57.6%.
"""
from __future__ import annotations

import math
import sqlite3
import sys
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB = ROOT / "app/src/main/assets/zhuyin_dict.db"
OUT = ROOT / "app/src/main/assets/bigrams.tsv"
MAX_PER_PREV = 40
MAX_TOTAL = 300_000
MIN_SCORE = 0.2


def derived_pairs(word_freq, total):
    pair_freq: dict[tuple[str, str], float] = defaultdict(float)
    words = set(word_freq)
    for w, f in word_freq.items():
        if len(w) < 2:
            continue
        for i in range(1, len(w)):
            a, b = w[:i], w[i:]
            if a in words and b in words:
                pair_freq[(a, b)] += f
    prev_total: dict[str, float] = defaultdict(float)
    for (a, _), v in pair_freq.items():
        prev_total[a] += v
    scored: dict[tuple[str, str], float] = {}
    for (a, b), v in pair_freq.items():
        pmi = math.log((v / prev_total[a]) / (word_freq[b] / total))
        score = min(4.0, max(0.0, pmi)) * math.log1p(v / 5000) / math.log1p(20)
        if score > MIN_SCORE:
            scored[(a, b)] = score
    return scored


def chewing_pairs(path: Path, word_freq, total):
    cand: dict[str, list[tuple[str, float, float]]] = defaultdict(list)
    with path.open(encoding="utf-8") as fh:
        for line in fh:
            if line.startswith("#"):
                continue
            parts = line.rstrip("\n").split("\t")
            if len(parts) != 3:
                continue
            a, b, prob_s = parts
            if a not in word_freq or b not in word_freq:
                continue
            prob = float(prob_s)
            if prob < 1e-5:
                continue
            pmi = math.log(prob / (word_freq[b] / total))
            score = min(4.0, max(0.0, pmi))
            if score >= 0.3:
                cand[a].append((b, score, prob))
    scored: dict[tuple[str, str], float] = {}
    for a, lst in cand.items():
        lst.sort(key=lambda x: -(x[1] * math.log1p(x[2] * 1e6)))
        for b, score, _ in lst[:MAX_PER_PREV]:
            scored[(a, b)] = score
    return scored


def main() -> None:
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    entries = con.execute("SELECT word, freq FROM entries").fetchall()
    word_freq: dict[str, int] = {}
    for w, f in entries:
        word_freq[w] = max(word_freq.get(w, 0), f)
    total = sum(f for _, f in entries)

    merged = derived_pairs(word_freq, total)
    print(f"derived pairs: {len(merged)}")
    if len(sys.argv) > 1:
        corpus = chewing_pairs(Path(sys.argv[1]), word_freq, total)
        print(f"chewing_v4 pairs: {len(corpus)}")
        for pair, score in corpus.items():
            if merged.get(pair, 0.0) < score:
                merged[pair] = score
    else:
        print("no chewing-v4.tsv given; derived-only output")

    items = sorted(
        merged.items(),
        key=lambda kv: -(kv[1] * math.log1p(word_freq.get(kv[0][0], 0))),
    )[:MAX_TOTAL]
    lines = [f"{a}\t{b}\t{round(s * 100)}" for (a, b), s in sorted(items)]
    OUT.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"wrote {len(lines)} bigram pairs to {OUT} ({OUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Offline top-1 evaluation for the Zhuyin 9-grid decoder.

Replicates the on-device ranking (exact tier + DAG/Viterbi beam search over
the bundled SQLite dictionary, HTC 11-key grid codes) in pure Python so
decoder parameters can be tuned with numbers instead of by feel.

Usage:
    python3 scripts/eval_decoder.py                 # current shipped params
    python3 scripts/eval_decoder.py --bonus 3.8 --bigram-weight 0   # old params
    python3 scripts/eval_decoder.py --sweep         # grid search bonus x bigram

Eval set: eval/sentences.txt, one sentence per line, words space-separated.
Input is simulated as the concatenated 9-grid codes of each word's most
frequent reading (no tone anchors), matching how continuous 9-grid typing
reaches the engine. A hit means the top candidate equals the sentence.
"""
from __future__ import annotations

import argparse
import math
import sqlite3
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB = ROOT / "app/src/main/assets/zhuyin_dict.db"
SENTENCES = ROOT / "eval/sentences.txt"
CORPUS_TOTAL_MASS = 50_000_000.0


def load():
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    entries = con.execute(
        "SELECT word, reading, base_reading, grid_code, freq FROM entries"
    ).fetchall()
    by_code: dict[str, list] = defaultdict(list)
    word_best: dict[str, tuple] = {}
    for w, r, b, g, f in entries:
        by_code[g].append((w, r, b, f))
        if w not in word_best or f > word_best[w][4]:
            word_best[w] = (w, r, b, g, f)
    for hits in by_code.values():
        hits.sort(key=lambda x: -x[3])
    bigrams: dict[tuple[str, str], float] = {}
    try:
        for prev, nxt, score in con.execute(
            "SELECT prev_word, next_word, score FROM bigrams"
        ):
            bigrams[(prev, nxt)] = score / 100.0
    except sqlite3.OperationalError:
        tsv = ROOT / "app/src/main/assets/bigrams.tsv"
        if tsv.exists():
            for line in tsv.read_text(encoding="utf-8").splitlines():
                prev, nxt, score = line.split("\t")
                bigrams[(prev, nxt)] = int(score) / 100.0
    return entries, by_code, word_best, bigrams


def decode(code, by_code, bigrams, bonus, bigram_weight, edge=12, per_edge=4, beam=5):
    cands = []
    for w, r, b, f in by_code.get(code, [])[:120]:
        cands.append((0, f + 10_000 + (5_000 if len(w) >= 2 else 0), w))
    n = len(code)
    dp: list[list] = [[] for _ in range(n + 1)]
    dp[0] = [([], 0.0)]
    for s in range(n):
        if not dp[s]:
            continue
        for e in range(s + 1, min(n, s + 12) + 1):
            matched = 0
            for w, r, b, f in by_code.get(code[s:e], [])[:edge]:
                if len(b) != e - s:
                    continue
                node = math.log((f + 1) / CORPUS_TOTAL_MASS) + (
                    len(w) * bonus if len(w) >= 2 else 0.0
                )
                for segs, sc in dp[s]:
                    bs = bigram_weight * bigrams.get((segs[-1], w), 0.0) if segs else 0.0
                    dp[e].append((segs + [w], sc + node + bs))
                matched += 1
                if matched >= per_edge:
                    break
        for p in range(s + 1, min(n, s + 12) + 1):
            if len(dp[p]) > beam:
                dp[p] = sorted(dp[p], key=lambda x: -x[1])[:beam]
    for segs, sc in sorted(dp[n], key=lambda x: -x[1])[:beam]:
        if len(segs) >= 2:
            cands.append((1, int(sc * 1000), "".join(segs)))
    if not cands:
        return None
    cands.sort(key=lambda x: (x[0], -x[1], len(x[2]), x[2]))
    return cands[0][2]


def evaluate(by_code, word_best, bigrams, bonus, bigram_weight, show=0):
    sentences = [line.split() for line in SENTENCES.read_text().splitlines() if line.strip()]
    hits = 0
    shown = 0
    for s in sentences:
        code = "".join(word_best[w][3] for w in s)
        got = decode(code, by_code, bigrams, bonus, bigram_weight)
        if got == "".join(s):
            hits += 1
        elif shown < show:
            print(f"  miss: {' '.join(s)} -> {got}")
            shown += 1
    return hits, len(sentences)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bonus", type=float, default=0.6, help="multi-char bonus per syllable")
    ap.add_argument("--bigram-weight", type=float, default=1.0)
    ap.add_argument("--sweep", action="store_true")
    ap.add_argument("--show-misses", type=int, default=0)
    args = ap.parse_args()
    _, by_code, word_best, bigrams = load()
    print(f"bigram pairs in DB: {len(bigrams)}")
    if args.sweep:
        for bonus in (0.0, 0.3, 0.6, 1.0, 2.0, 3.8):
            for bw in (0.0, 0.5, 1.0, 1.5):
                h, total = evaluate(by_code, word_best, bigrams, bonus, bw)
                print(f"bonus={bonus} bigram_weight={bw} top1={h}/{total}={h/total:.3f}")
    else:
        h, total = evaluate(by_code, word_best, bigrams, args.bonus, args.bigram_weight, args.show_misses)
        print(f"bonus={args.bonus} bigram_weight={args.bigram_weight} top1={h}/{total}={h/total:.3f}")


if __name__ == "__main__":
    main()

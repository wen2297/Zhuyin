#!/usr/bin/env python3
"""Offline evaluation for incremental prediction + next-word association.

Simulates two TouchPal-style behaviours against the eval sentences:

1. Next-word association: after committing word W, rank predicted next
   words. Old behaviour = continuation suffixes of dictionary words that
   start with W's first/last char (SqliteDictStore.queryAssociations).
   New behaviour = corpus-bigram next words + neural-model top-K,
   reranked by bigram PMI + neural score + candidate log-frequency.

2. Prefix completion: while typing a word's 9-grid code, after typing all
   but the last key (and after 2 keys), rank completions whose grid code
   starts with the typed prefix. Old behaviour has no completions (only
   exact matches of the typed code itself), so the target word can only
   appear if some other word with the same full code equals it (never for
   longer targets). New behaviour ranks longer completions by
   log-frequency + context (bigram/neural vs previous word).

Personal learning is not simulated (no personal data in eval).
"""
from __future__ import annotations

import argparse
import base64
import json
import math
import sqlite3
import time
from collections import defaultdict
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app/src/main/assets"
DB = ASSETS / "zhuyin_dict.db"


def load_all():
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    entries = con.execute(
        "SELECT word, reading, base_reading, grid_code, first_char, freq FROM entries"
    ).fetchall()
    by_code = defaultdict(list)
    by_first = defaultdict(list)
    word_best = {}
    for w, r, b, g, fc, f in entries:
        by_code[g].append((w, f))
        by_first[fc].append((w, f))
        if w not in word_best or f > word_best[w][1]:
            word_best[w] = (g, f)
    for hits in by_code.values():
        hits.sort(key=lambda x: -x[1])
    for hits in by_first.values():
        hits.sort(key=lambda x: -x[1])
    # prefix index: sorted list of (code, word, freq) for range scans
    prefix_rows = sorted((g, w, f) for w, r, b, g, fc, f in entries)
    bigrams = {}
    bigram_next = defaultdict(list)
    for tsv in sorted(ASSETS.glob("bigrams*.tsv")):
        for line in tsv.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            prev, nxt, score = line.split("\t")
            s = int(score) / 100.0
            bigrams[(prev, nxt)] = s
            bigram_next[prev].append((nxt, s))
    for lst in bigram_next.values():
        lst.sort(key=lambda x: -x[1])
    return by_code, by_first, word_best, prefix_rows, bigrams, bigram_next


class Neural:
    def __init__(self):
        vocab = [l.strip() for l in (ASSETS / "model_vocab.tsv").read_text(
            encoding="utf-8").splitlines() if l.strip()]
        meta = json.loads((ASSETS / "model_meta.json").read_text(encoding="utf-8"))
        self.dim = int(meta["dim"])
        self.scale = float(meta["context_scale"]) * float(meta["candidate_scale"])
        b64 = "".join(p.read_text(encoding="utf-8")
                      for p in sorted(ASSETS.glob("model_emb_*.b64")))
        raw = np.frombuffer(base64.b64decode(b64), dtype=np.int8)
        half = len(vocab) * self.dim
        self.ctx = raw[:half].reshape(len(vocab), self.dim).astype(np.float32)
        self.cand = raw[half:half * 2].reshape(len(vocab), self.dim).astype(np.float32)
        self.vocab = vocab
        self.index = {w: i for i, w in enumerate(vocab)}
        self._topk_cache = {}

    def score(self, prev, nxt):
        pi, ni = self.index.get(prev), self.index.get(nxt)
        if pi is None or ni is None:
            return 0.0
        return float(self.ctx[pi] @ self.cand[ni]) * self.scale

    def topk(self, prev, k=60):
        if prev in self._topk_cache:
            return self._topk_cache[prev]
        pi = self.index.get(prev)
        if pi is None:
            self._topk_cache[prev] = []
            return []
        scores = self.cand @ self.ctx[pi] * self.scale
        idx = np.argpartition(-scores, k)[:k]
        idx = idx[np.argsort(-scores[idx])]
        out = [(self.vocab[i], float(scores[i])) for i in idx]
        self._topk_cache[prev] = out
        return out


def load_sentences(path):
    out = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            out.append(line.split())
    return out


def old_associations(prev, by_first, limit=14):
    result, seen = [], set()
    for ch in ([prev[0]] + ([prev[-1]] if len(prev) > 1 else [])):
        for w, f in by_first.get(ch, [])[:limit * 2]:
            cont = w[len(ch):] if w.startswith(ch) and len(w) > len(ch) else (
                w[1:] if len(w) > 1 else "")
            if cont and cont not in seen:
                seen.add(cont)
                result.append(cont)
                if len(result) >= limit:
                    return result
    return result


def new_associations(prev, bigram_next, bigrams, neural, word_best,
                     freq_alpha, limit=14):
    cand = {}
    for nxt, s in bigram_next.get(prev, [])[:80]:
        cand[nxt] = cand.get(nxt, 0.0) + s
    for nxt, ns in neural.topk(prev, 60):
        cand[nxt] = cand.get(nxt, 0.0) + 0.3 * ns + bigrams.get((prev, nxt), 0.0) \
            if nxt not in cand else cand[nxt] + 0.3 * ns
    scored = []
    for w, s in cand.items():
        if w == prev:
            continue
        freq = word_best.get(w, (None, 0))[1]
        scored.append((s + freq_alpha * math.log(freq + 1), w))
    scored.sort(reverse=True)
    return [w for _, w in scored[:limit]]


def eval_association(sentences, by_first, bigram_next, bigrams, neural,
                     word_best, freq_alpha):
    pairs = [(s[i], s[i + 1]) for s in sentences for i in range(len(s) - 1)]
    stats = {"old": [0, 0, 0], "new": [0, 0, 0]}
    for prev, nxt in pairs:
        for name, ranked in (
            ("old", old_associations(prev, by_first)),
            ("new", new_associations(prev, bigram_next, bigrams, neural,
                                     word_best, freq_alpha)),
        ):
            if nxt in ranked[:1]:
                stats[name][0] += 1
            if nxt in ranked[:5]:
                stats[name][1] += 1
            if nxt in ranked[:14]:
                stats[name][2] += 1
    n = len(pairs)
    for name in ("old", "new"):
        t1, t5, t14 = stats[name]
        print(f"assoc {name}: pairs={n} top1={t1/n:.3f} top5={t5/n:.3f} top14={t14/n:.3f}")
    return stats


def completions_for(prefix, prefix_rows, limit_scan=4000):
    import bisect
    lo = bisect.bisect_left(prefix_rows, (prefix,))
    hi = bisect.bisect_left(prefix_rows, (prefix[:-1] + chr(ord(prefix[-1]) + 1),)) \
        if prefix else len(prefix_rows)
    rows = [r for r in prefix_rows[lo:hi] if len(r[0]) > len(prefix)]
    rows.sort(key=lambda r: -r[2])
    return rows[:limit_scan]


def eval_prefix(sentences, word_best, prefix_rows, bigrams, neural,
                freq_alpha, ctx_weight=1.0):
    # typed = full code minus last key; target = the word itself.
    cases = []
    for s in sentences:
        for i, w in enumerate(s):
            code = word_best.get(w, (None, 0))[0]
            if code and len(code) >= 3:
                cases.append((s[i - 1] if i else None, w, code[:-1]))
    for label, use_ctx in (("freq-only", False), ("freq+ctx", True)):
        hits = [0, 0, 0]
        for prev, target, prefix in cases:
            rows = completions_for(prefix, prefix_rows, 300)
            best = {}
            for code, w, f in rows:
                s = math.log(f + 1)
                if use_ctx and prev:
                    s += ctx_weight * (bigrams.get((prev, w), 0.0)
                                       + 0.3 * neural.score(prev, w))
                if w not in best or s > best[w]:
                    best[w] = s
            ranked = [w for w, _ in sorted(best.items(), key=lambda x: -x[1])]
            if target in ranked[:1]:
                hits[0] += 1
            if target in ranked[:5]:
                hits[1] += 1
            if target in ranked[:10]:
                hits[2] += 1
        n = len(cases)
        print(f"prefix-completion {label}: cases={n} top1={hits[0]/n:.3f} "
              f"top5={hits[1]/n:.3f} top10={hits[2]/n:.3f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sentences", type=Path,
                    default=ROOT / "eval/sentences_v2.txt")
    ap.add_argument("--freq-alpha", type=float, default=0.15)
    args = ap.parse_args()
    t0 = time.perf_counter()
    by_code, by_first, word_best, prefix_rows, bigrams, bigram_next = load_all()
    neural = Neural()
    sentences = load_sentences(args.sentences)
    print(f"sentences={args.sentences} ({len(sentences)}) "
          f"load={time.perf_counter()-t0:.1f}s")
    eval_association(sentences, by_first, bigram_next, bigrams, neural,
                     word_best, args.freq_alpha)
    eval_prefix(sentences, word_best, prefix_rows, bigrams, neural,
                args.freq_alpha)


if __name__ == "__main__":
    main()

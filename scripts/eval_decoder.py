#!/usr/bin/env python3
"""Offline top-1 evaluation for the Zhuyin 9-grid decoder.

Replicates the on-device ranking (exact tier + DAG/Viterbi beam search over
the bundled SQLite dictionary, HTC 11-key grid codes) in pure Python so
decoder parameters can be tuned with numbers instead of by feel. Corpus
bigram score and the on-device neural embedding model score are both
included, mirroring ViterbiDecoder.kt (CORPUS_BIGRAM_WEIGHT=1.0,
NEURAL_WEIGHT=0.3, MULTI_CHAR_BONUS=0.0 as shipped).

Usage:
    python3 scripts/eval_decoder.py                          # shipped params, old eval set
    python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt
    python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt --bigram-weight 0 --neural-weight 0
    python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt --neural-weight 0   # bigram only
    python3 scripts/eval_decoder.py --model-dir /tmp/old_model --model-dim 48 --model-scale 0.001087
    python3 scripts/eval_decoder.py --sweep                  # bonus x bigram grid
    python3 scripts/eval_decoder.py --sweep-neural           # neural weight grid

Eval sets: eval/sentences.txt (481 hand-written sentences) and
eval/sentences_v2.txt (3000 held-out Tatoeba sentences, see eval/README.md).
One sentence per line, words space-separated; lines starting with '#' are
ignored. Input is simulated as the concatenated 9-grid codes of each word's
most frequent reading (no tone anchors), matching how continuous 9-grid
typing reaches the engine. A hit means the top candidate equals the
sentence. Numbers from the two eval sets are NOT comparable to each other.

Neural model assets are read from --model-dir (default app assets):
model_vocab.tsv + model_emb_*.b64 (base64 of context||candidate int8 bytes)
+ model_meta.json (dim/scales, written by scripts/train_neural_model.py).
For older asset sets without model_meta.json pass --model-dim and
--model-scale (context_scale * candidate_scale from NeuralModel.kt).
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

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app/src/main/assets"
DB = ASSETS / "zhuyin_dict.db"
CORPUS_TOTAL_MASS = 50_000_000.0


def load_dict_and_bigrams():
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    entries = con.execute(
        "SELECT word, reading, base_reading, grid_code, freq FROM entries"
    ).fetchall()
    by_code = defaultdict(list)
    word_best = {}
    for w, r, b, g, f in entries:
        by_code[g].append((w, r, b, f))
        if w not in word_best or f > word_best[w][4]:
            word_best[w] = (w, r, b, g, f)
    for hits in by_code.values():
        hits.sort(key=lambda x: -x[3])
    bigrams = {}
    try:
        for prev, nxt, score in con.execute(
            "SELECT prev_word, next_word, score FROM bigrams"
        ):
            bigrams[(prev, nxt)] = score / 100.0
    except sqlite3.OperationalError:
        # Shipped app loads bigrams.tsv + bigrams_2..6.tsv (300k pairs);
        # load all of them, not just the first file.
        for tsv in sorted(ASSETS.glob("bigrams*.tsv")):
            for line in tsv.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                prev, nxt, score = line.split("\t")
                bigrams[(prev, nxt)] = int(score) / 100.0
    return by_code, word_best, bigrams


class NeuralModel:
    """Int8 embedding LM, same scoring as NeuralModel.kt."""

    def __init__(self, model_dir, dim=None, scale=None):
        vocab = [
            line.strip()
            for line in (model_dir / "model_vocab.tsv").read_text(encoding="utf-8").splitlines()
            if line.strip()
        ]
        meta_path = model_dir / "model_meta.json"
        if meta_path.exists():
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            dim = dim or int(meta["dim"])
            if scale is None:
                scale = float(meta["context_scale"]) * float(meta["candidate_scale"])
        if dim is None or scale is None:
            raise SystemExit(
                f"{model_dir} has no model_meta.json; pass --model-dim and --model-scale"
            )
        b64 = "".join(
            p.read_text(encoding="utf-8")
            for p in sorted(model_dir.glob("model_emb_*.b64"))
        )
        raw = base64.b64decode(b64)
        half = len(vocab) * dim
        assert len(raw) >= half * 2, f"model asset truncated: {len(raw)} < {half * 2}"
        self.context = memoryview(raw[:half]).cast("b")
        self.candidate = memoryview(raw[half:half * 2]).cast("b")
        self.index = {w: i for i, w in enumerate(vocab)}
        self.dim = dim
        self.scale = scale
        self.vocab_size = len(vocab)
        self._cache = {}

    def score(self, prev_word, next_word):
        key = (prev_word, next_word)
        cached = self._cache.get(key)
        if cached is not None:
            return cached
        pi = self.index.get(prev_word)
        ni = self.index.get(next_word)
        if pi is None or ni is None:
            self._cache[key] = 0.0
            return 0.0
        p_off = pi * self.dim
        n_off = ni * self.dim
        total = 0
        ctx, cand = self.context, self.candidate
        for i in range(self.dim):
            total += ctx[p_off + i] * cand[n_off + i]
        result = total * self.scale
        self._cache[key] = result
        return result


def decode(code, by_code, bigrams, bonus, bigram_weight,
           neural=None, neural_weight=0.0, edge=12, per_edge=4, beam=5):
    cands = []
    for w, r, b, f in by_code.get(code, [])[:120]:
        cands.append((0, f + 10_000 + (5_000 if len(w) >= 2 else 0), w))
    n = len(code)
    dp = [[] for _ in range(n + 1)]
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
                    extra = 0.0
                    if segs:
                        if bigram_weight:
                            extra += bigram_weight * bigrams.get((segs[-1], w), 0.0)
                        if neural is not None and neural_weight:
                            extra += neural_weight * neural.score(segs[-1], w)
                    dp[e].append((segs + [w], sc + node + extra))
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


def load_sentences(path):
    sentences = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            sentences.append(line.split())
    return sentences


def evaluate(sentences, by_code, word_best, bigrams, bonus, bigram_weight,
             neural=None, neural_weight=0.0, show=0):
    hits = 0
    shown = 0
    skipped = 0
    for s in sentences:
        if any(w not in word_best for w in s):
            skipped += 1
            continue
        code = "".join(word_best[w][3] for w in s)
        got = decode(code, by_code, bigrams, bonus, bigram_weight,
                     neural, neural_weight)
        if got == "".join(s):
            hits += 1
        elif shown < show:
            print(f"  miss: {' '.join(s)} -> {got}")
            shown += 1
    return hits, len(sentences) - skipped, skipped


def bench_neural(neural, rounds=200_000):
    """Desktop pure-Python int8 dot latency per candidate (microseconds).

    Python loop overhead dominates; this is an upper-bound sanity check,
    not an on-device number. See eval/bench_neural_dot.c for a compiled
    desktop loop closer to the Kotlin implementation.
    """
    words = list(neural.index)[:1000]
    pairs = [(words[i % len(words)], words[(i * 7 + 13) % len(words)])
             for i in range(rounds)]
    start = time.perf_counter()
    total = 0.0
    for prev, nxt in pairs:
        pi, ni = neural.index[prev], neural.index[nxt]
        p_off, n_off = pi * neural.dim, ni * neural.dim
        s = 0
        for i in range(neural.dim):
            s += neural.context[p_off + i] * neural.candidate[n_off + i]
        total += s
    elapsed = time.perf_counter() - start
    print(f"bench dim={neural.dim} vocab={neural.vocab_size} "
          f"{elapsed / rounds * 1e6:.2f} us/candidate (desktop CPython loop, "
          f"checksum={total:.0f})")
    return elapsed / rounds * 1e6


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sentences", type=Path, default=ROOT / "eval/sentences.txt",
                    help="eval file, words space-separated (default eval/sentences.txt)")
    ap.add_argument("--bonus", type=float, default=0.0,
                    help="multi-char bonus per syllable (shipped MULTI_CHAR_BONUS=0.0)")
    ap.add_argument("--bigram-weight", type=float, default=1.0)
    ap.add_argument("--neural-weight", type=float, default=0.3,
                    help="neural model weight (shipped NEURAL_WEIGHT=0.3; 0 disables)")
    ap.add_argument("--model-dir", type=Path, default=ASSETS,
                    help="dir with model_vocab.tsv/model_emb_*.b64/model_meta.json")
    ap.add_argument("--model-dim", type=int, default=None)
    ap.add_argument("--model-scale", type=float, default=None,
                    help="context_scale*candidate_scale (only if no model_meta.json)")
    ap.add_argument("--sweep", action="store_true", help="bonus x bigram grid")
    ap.add_argument("--sweep-neural", action="store_true", help="neural weight grid")
    ap.add_argument("--bench-neural", action="store_true",
                    help="desktop per-candidate dot latency, then exit")
    ap.add_argument("--show-misses", type=int, default=0)
    args = ap.parse_args()

    neural = None
    if args.neural_weight or args.bench_neural or args.sweep_neural:
        neural = NeuralModel(args.model_dir, args.model_dim, args.model_scale)
        print(f"neural model: dim={neural.dim} vocab={neural.vocab_size} "
              f"scale={neural.scale:.6g} dir={args.model_dir}")
    if args.bench_neural:
        bench_neural(neural)
        return

    by_code, word_best, bigrams = load_dict_and_bigrams()
    sentences = load_sentences(args.sentences)
    print(f"sentences: {args.sentences} ({len(sentences)} lines)")
    print(f"bigram pairs loaded: {len(bigrams)}")

    def run(bonus, bw, nw, show=0):
        h, total, skipped = evaluate(sentences, by_code, word_best, bigrams,
                                     bonus, bw, neural, nw, show)
        print(f"bonus={bonus} bigram_weight={bw} neural_weight={nw} "
              f"top1={h}/{total}={h/total:.3f}" + (f" skipped={skipped}" if skipped else ""))
        return h, total

    if args.sweep:
        for bonus in (0.0, 0.3, 0.6, 1.0, 2.0, 3.8):
            for bw in (0.0, 0.5, 1.0, 1.5):
                run(bonus, bw, args.neural_weight)
    elif args.sweep_neural:
        for nw in (0.0, 0.1, 0.15, 0.2, 0.25, 0.3, 0.4):
            run(args.bonus, args.bigram_weight, nw)
    else:
        run(args.bonus, args.bigram_weight, args.neural_weight, args.show_misses)


if __name__ == "__main__":
    main()

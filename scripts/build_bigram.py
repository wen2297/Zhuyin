#!/usr/bin/env python3
"""Derive corpus bigram scores from the bundled lexicon itself.

No external corpus is introduced (licensing stays with the existing
libchewing / rime-essay derived dictionary; see NOTICE.md). Every
multi-character entry whose split parts are both dictionary words
contributes its frequency to that (prev, next) pair -- e.g. the entry
我們大家 contributes 我們->大家. Scores are a capped, frequency-damped
PMI: how much more likely `next` is after `prev` than its base rate.

Output: app/src/main/assets/bigrams.tsv  (prev<TAB>next<TAB>score*100)
Loaded into the on-device DB on first run by SqliteDictStore.
"""
from __future__ import annotations

import math
import sqlite3
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DB = ROOT / "app/src/main/assets/zhuyin_dict.db"
OUT = ROOT / "app/src/main/assets/bigrams.tsv"
MAX_PER_PREV = 40
MIN_SCORE = 0.2


def main() -> None:
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    entries = con.execute("SELECT word, freq FROM entries").fetchall()
    word_freq: dict[str, int] = {}
    for w, f in entries:
        word_freq[w] = max(word_freq.get(w, 0), f)
    words = set(word_freq)
    total = sum(f for _, f in entries)

    pair_freq: dict[tuple[str, str], float] = defaultdict(float)
    for w, f in entries:
        if len(w) < 2:
            continue
        for i in range(1, len(w)):
            a, b = w[:i], w[i:]
            if a in words and b in words:
                pair_freq[(a, b)] += f

    prev_total: dict[str, float] = defaultdict(float)
    for (a, _), v in pair_freq.items():
        prev_total[a] += v

    scored: dict[str, list[tuple[str, float]]] = defaultdict(list)
    for (a, b), v in pair_freq.items():
        pmi = math.log((v / prev_total[a]) / (word_freq[b] / total))
        score = min(4.0, max(0.0, min(4.0, pmi)) * math.log1p(v / 5000) / math.log1p(20))
        if score > MIN_SCORE:
            scored[a].append((b, score))

    lines = []
    for a in sorted(scored):
        for b, score in sorted(scored[a], key=lambda x: -x[1])[:MAX_PER_PREV]:
            lines.append(f"{a}\t{b}\t{round(score * 100)}")
    OUT.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"wrote {len(lines)} bigram pairs to {OUT} ({OUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Build app/src/main/assets/zhuyin_dict.tsv from open-source libchewing-data.

Output format (UTF-8 TSV, no header):
    <phrase>\t<zhuyin_no_spaces>\t<frequency>
Example:
    你好\tㄋㄧˇㄏㄠˇ\t1227
"""

from __future__ import annotations

import argparse
import csv
import os
import subprocess
import sys
import tempfile
from collections import defaultdict
from pathlib import Path

ZHUYIN_SYMBOLS = set("ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄧㄨㄩㄦ")
TONE_MARKS = set("ˊˇˋ˙")
VALID_BOPOMOFO_CHARS = ZHUYIN_SYMBOLS | TONE_MARKS

# Essential everyday Taiwan phrases ensured to be present with healthy frequency
ESSENTIAL_PHRASES: list[tuple[str, str, int]] = [
    ("你好", "ㄋㄧˇㄏㄠˇ", 5000),
    ("九宮格", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ", 1200),
    ("注音", "ㄓㄨˋㄧㄣ", 3000),
    ("輸入法", "ㄕㄨㄖㄨˋㄈㄚˇ", 3000),
    ("九宮格注音", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊㄓㄨˋㄧㄣ", 1000),
    ("台灣", "ㄊㄞˊㄨㄢ", 124258),
    ("臺灣", "ㄊㄞˊㄨㄢ", 50000),
    ("謝謝", "ㄒㄧㄝˋㄒㄧㄝ˙", 20000),
    ("對不起", "ㄉㄨㄟˋㄅㄨˋㄑㄧˇ", 10000),
    ("沒關係", "ㄇㄟˊㄍㄨㄢㄒㄧ", 10000),
    ("早安", "ㄗㄠˇㄢ", 8000),
    ("晚安", "ㄨㄢˇㄢ", 8000),
    ("手機", "ㄕㄡˇㄐㄧ", 15000),
    ("鍵盤", "ㄐㄧㄢˋㄆㄢˊ", 10000),
]


def is_cjk_char(ch: str) -> bool:
    cp = ord(ch)
    return (
        0x4E00 <= cp <= 0x9FFF
        or 0x3400 <= cp <= 0x4DBF
        or 0xF900 <= cp <= 0xFAFF
        or 0x20000 <= cp <= 0x2FA1F
        or ch == "〇"
    )


def is_valid_phrase(phrase: str) -> bool:
    if not phrase or len(phrase) > 12:
        return False
    return all(is_cjk_char(ch) for ch in phrase)


def normalize_syllable(raw_syllable: str) -> str | None:
    s = raw_syllable.strip()
    if not s:
        return None
    # Handle leading neutral tone mark if any source uses ˙ㄉㄜ -> ㄉㄜ˙
    if s.startswith("˙") and len(s) > 1:
        s = s[1:] + "˙"
    if not all(ch in VALID_BOPOMOFO_CHARS for ch in s):
        return None
    tone_count = sum(1 for ch in s if ch in TONE_MARKS)
    if tone_count > 1:
        return None
    if tone_count == 1 and s[-1] not in TONE_MARKS:
        return None
    phonetic = s[:-1] if tone_count == 1 else s
    if not phonetic or len(phonetic) > 3:
        return None
    if not all(ch in ZHUYIN_SYMBOLS for ch in phonetic):
        return None
    return s


def parse_bopomofo_field(phrase: str, raw_bopomofo: str) -> str | None:
    syllables = raw_bopomofo.strip().split()
    if len(syllables) != len(phrase):
        return None
    normalized: list[str] = []
    for syl in syllables:
        norm = normalize_syllable(syl)
        if norm is None:
            return None
        normalized.append(norm)
    return "".join(normalized)


def load_chewing_csv(path: Path, entries: dict[tuple[str, str], int], use_order_fallback: bool) -> None:
    reading_rank: dict[str, int] = defaultdict(int)
    with path.open("r", encoding="utf-8") as f:
        reader = csv.reader(f)
        for row in reader:
            if not row or row[0].startswith("#") or len(row) < 3:
                continue
            phrase = row[0].strip()
            if not is_valid_phrase(phrase):
                continue
            try:
                freq = int(row[1].strip())
            except ValueError:
                continue
            zhuyin = parse_bopomofo_field(phrase, row[2])
            if zhuyin is None:
                continue

            if freq <= 0:
                if use_order_fallback:
                    rank = reading_rank[zhuyin]
                    reading_rank[zhuyin] = rank + 1
                    freq = max(1, 50 - rank)
                else:
                    freq = 1

            key = (phrase, zhuyin)
            if key not in entries or freq > entries[key]:
                entries[key] = freq


def ensure_source_dir(source_dir: Path | None) -> tuple[Path, tempfile.TemporaryDirectory[str] | None]:
    if source_dir is not None:
        return source_dir, None
    tmp = tempfile.TemporaryDirectory(prefix="libchewing-data-")
    repo_url = "https://github.com/chewing/libchewing-data.git"
    subprocess.run(
        ["git", "clone", "--depth", "1", repo_url, tmp.name],
        check=True,
    )
    return Path(tmp.name), tmp


def build_dictionary(source_dir: Path, output_path: Path, max_phrases: int) -> None:
    chewing_dir = source_dir / "dict" / "chewing"
    tsi_csv = chewing_dir / "tsi.csv"
    word_csv = chewing_dir / "word.csv"

    if not tsi_csv.exists() or not word_csv.exists():
        raise FileNotFoundError(
            f"Expected tsi.csv and word.csv in {chewing_dir}"
        )

    entries: dict[tuple[str, str], int] = {}
    # Load phrases & single chars with real corpus frequencies first
    load_chewing_csv(tsi_csv, entries, use_order_fallback=False)
    # Fill in comprehensive single-character coverage from word.csv
    load_chewing_csv(word_csv, entries, use_order_fallback=True)

    # Guarantee essential everyday Taiwan terms
    for phrase, zhuyin, min_freq in ESSENTIAL_PHRASES:
        key = (phrase, zhuyin)
        if key not in entries or entries[key] < min_freq:
            entries[key] = min_freq

    singles: list[tuple[str, str, int]] = []
    phrases: list[tuple[str, str, int]] = []

    for (phrase, zhuyin), freq in entries.items():
        if len(phrase) == 1:
            singles.append((phrase, zhuyin, freq))
        else:
            phrases.append((phrase, zhuyin, freq))

    # Sort multi-character phrases by descending frequency and trim to target cap
    phrases.sort(key=lambda item: (-item[2], len(item[0]), item[0], item[1]))
    if max_phrases > 0 and len(phrases) > max_phrases:
        phrases = phrases[:max_phrases]

    all_rows = singles + phrases
    all_rows.sort(key=lambda item: (-item[2], len(item[0]), item[0], item[1]))

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("w", encoding="utf-8", newline="\n") as out:
        for phrase, zhuyin, freq in all_rows:
            out.write(f"{phrase}\t{zhuyin}\t{freq}\n")

    unique_single_chars = len({item[0] for item in singles})
    unique_phrases = len({item[0] for item in phrases})
    size_kb = output_path.stat().st_size / 1024.0
    print(
        f"Generated {output_path}: {len(all_rows)} total entries "
        f"({len(singles)} single-char readings covering {unique_single_chars} unique chars, "
        f"{len(phrases)} phrase entries covering {unique_phrases} unique phrases, "
        f"{size_kb:.1f} KB)"
    )

    if unique_single_chars < 5000:
        raise RuntimeError(f"Too few single chars: {unique_single_chars} < 5000")
    if len(phrases) < 20000:
        raise RuntimeError(f"Too few phrase entries: {len(phrases)} < 20000")


def main() -> int:
    parser = argparse.ArgumentParser(description="Build Zhuyin TSV dictionary from libchewing-data.")
    parser.add_argument(
        "--source-dir",
        type=Path,
        default=None,
        help="Path to local libchewing-data checkout (clones from GitHub if omitted).",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=Path("app/src/main/assets/zhuyin_dict.tsv"),
        help="Output TSV path.",
    )
    parser.add_argument(
        "--max-phrases",
        type=int,
        default=45000,
        help="Maximum number of multi-character phrase entries to retain (0 = unlimited).",
    )
    args = parser.parse_args()

    src_dir, tmp_handle = ensure_source_dir(args.source_dir)
    try:
        build_dictionary(src_dir, args.output, args.max_phrases)
    finally:
        if tmp_handle is not None:
            tmp_handle.cleanup()
    return 0


if __name__ == "__main__":
    sys.exit(main())

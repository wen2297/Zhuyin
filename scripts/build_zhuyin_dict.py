#!/usr/bin/env python3
"""Build app/src/main/assets/zhuyin_dict.tsv from open-source Traditional Chinese Zhuyin dictionaries.

Primary source:
    - https://raw.githubusercontent.com/chewing/libchewing/master/data/tsi.src
    - https://raw.githubusercontent.com/chewing/libchewing/master/data/phone.cin

Fallback open-source source (when upstream libchewing moved data to libchewing-data submodule):
    - https://github.com/chewing/libchewing-data.git (dict/chewing/tsi.csv + word.csv)

Output format (UTF-8 TSV, no header):
    <phrase>\t<zhuyin_no_spaces>\t<frequency>
Example:
    你好\tㄋㄧˇㄏㄠˇ\t5000
"""

from __future__ import annotations

import argparse
import csv
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from collections import defaultdict
from pathlib import Path

RAW_TSI_SRC_URL = "https://raw.githubusercontent.com/chewing/libchewing/master/data/tsi.src"
RAW_PHONE_CIN_URL = "https://raw.githubusercontent.com/chewing/libchewing/master/data/phone.cin"
FALLBACK_REPO_URL = "https://github.com/chewing/libchewing-data.git"

ZHUYIN_SYMBOLS = set("ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄧㄨㄩㄦ")
TONE_MARKS = set("ˊˇˋ˙")
VALID_BOPOMOFO_CHARS = ZHUYIN_SYMBOLS | TONE_MARKS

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


def parse_bopomofo_syllables(phrase: str, syllables: list[str]) -> str | None:
    if len(syllables) != len(phrase):
        return None
    normalized: list[str] = []
    for syl in syllables:
        norm = normalize_syllable(syl)
        if norm is None:
            return None
        normalized.append(norm)
    return "".join(normalized)


def load_tsi_src_lines(lines: list[str], entries: dict[tuple[str, str], int]) -> int:
    count = 0
    for raw_line in lines:
        line = raw_line.split("#", 1)[0].strip()
        if not line:
            continue
        tokens = line.split()
        if len(tokens) < 3:
            continue
        phrase = tokens[0].strip()
        if not is_valid_phrase(phrase):
            continue
        try:
            freq = max(1, int(tokens[1]))
        except ValueError:
            continue
        zhuyin = parse_bopomofo_syllables(phrase, tokens[2:])
        if zhuyin is None:
            continue
        key = (phrase, zhuyin)
        if key not in entries or freq > entries[key]:
            entries[key] = freq
        count += 1
    return count


def load_phone_cin_lines(lines: list[str], entries: dict[tuple[str, str], int]) -> int:
    keyname_map: dict[str, str] = {}
    in_keyname = False
    in_chardef = False
    reading_rank: dict[str, int] = defaultdict(int)
    count = 0

    for raw_line in lines:
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line == "%keyname begin":
            in_keyname = True
            continue
        if line == "%keyname end":
            in_keyname = False
            continue
        if line == "%chardef begin":
            in_chardef = True
            continue
        if line == "%chardef end":
            in_chardef = False
            continue

        parts = line.split()
        if len(parts) < 2:
            continue
        if in_keyname:
            keyname_map[parts[0]] = parts[1]
        elif in_chardef:
            key_seq, ch = parts[0], parts[1]
            if len(ch) != 1 or not is_valid_phrase(ch):
                continue
            mapped = [keyname_map.get(k) for k in key_seq]
            if any(m is None for m in mapped):
                continue
            zhuyin = normalize_syllable("".join(mapped))  # type: ignore[arg-type]
            if zhuyin is None:
                continue
            rank = reading_rank[zhuyin]
            reading_rank[zhuyin] = rank + 1
            freq = max(1, 50 - rank)
            key = (ch, zhuyin)
            if key not in entries or freq > entries[key]:
                entries[key] = freq
            count += 1
    return count


def load_chewing_csv(path: Path, entries: dict[tuple[str, str], int], use_order_fallback: bool) -> int:
    reading_rank: dict[str, int] = defaultdict(int)
    count = 0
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
            zhuyin = parse_bopomofo_syllables(phrase, row[2].strip().split())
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
            count += 1
    return count


def fetch_url_lines(url: str, timeout: int = 15) -> list[str] | None:
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Zhuyin9GridIME-DictBuilder/1.0"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            return resp.read().decode("utf-8").splitlines()
    except (urllib.error.URLError, TimeoutError, OSError, UnicodeDecodeError):
        return None


def try_load_primary_raw_sources(entries: dict[tuple[str, str], int]) -> bool:
    tsi_lines = fetch_url_lines(RAW_TSI_SRC_URL)
    phone_lines = fetch_url_lines(RAW_PHONE_CIN_URL)
    if not tsi_lines or not phone_lines:
        return False
    tsi_count = load_tsi_src_lines(tsi_lines, entries)
    phone_count = load_phone_cin_lines(phone_lines, entries)
    print(f"Loaded primary libchewing raw sources: tsi.src={tsi_count}, phone.cin={phone_count}")
    return tsi_count > 0 and phone_count > 0


def load_fallback_chewing_data(source_dir: Path | None, entries: dict[tuple[str, str], int]) -> None:
    tmp_handle: tempfile.TemporaryDirectory[str] | None = None
    try:
        if source_dir is None:
            tmp_handle = tempfile.TemporaryDirectory(prefix="libchewing-data-")
            subprocess.run(
                ["git", "clone", "--depth", "1", FALLBACK_REPO_URL, tmp_handle.name],
                check=True,
            )
            resolved = Path(tmp_handle.name)
        else:
            resolved = source_dir

        tsi_src = resolved / "data" / "tsi.src"
        phone_cin = resolved / "data" / "phone.cin"
        if tsi_src.is_file() and phone_cin.is_file():
            load_tsi_src_lines(tsi_src.read_text(encoding="utf-8").splitlines(), entries)
            load_phone_cin_lines(phone_cin.read_text(encoding="utf-8").splitlines(), entries)
            return

        chewing_dir = resolved / "dict" / "chewing"
        tsi_csv = chewing_dir / "tsi.csv"
        word_csv = chewing_dir / "word.csv"
        if not tsi_csv.exists() or not word_csv.exists():
            raise FileNotFoundError(f"Expected tsi.csv and word.csv in {chewing_dir}")

        tsi_count = load_chewing_csv(tsi_csv, entries, use_order_fallback=False)
        word_count = load_chewing_csv(word_csv, entries, use_order_fallback=True)
        print(f"Loaded fallback libchewing-data CSVs: tsi.csv={tsi_count}, word.csv={word_count}")
    finally:
        if tmp_handle is not None:
            tmp_handle.cleanup()


def write_dictionary(entries: dict[tuple[str, str], int], output_path: Path, max_phrases: int) -> None:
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
    parser = argparse.ArgumentParser(description="Build Zhuyin TSV dictionary from libchewing sources.")
    parser.add_argument(
        "--source-dir",
        type=Path,
        default=None,
        help="Optional local checkout directory (if omitted, tries raw libchewing tsi.src/phone.cin then falls back to libchewing-data).",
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

    entries: dict[tuple[str, str], int] = {}
    if args.source_dir is not None:
        load_fallback_chewing_data(args.source_dir, entries)
    else:
        if not try_load_primary_raw_sources(entries):
            print("Primary raw tsi.src/phone.cin unavailable; falling back to chewing/libchewing-data...")
            load_fallback_chewing_data(None, entries)

    write_dictionary(entries, args.output, args.max_phrases)
    return 0


if __name__ == "__main__":
    sys.exit(main())

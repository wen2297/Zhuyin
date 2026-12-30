#!/usr/bin/env python3
"""
Merge open-source McBopomofo (openvanilla/McBopomofo, MIT License) lexicon into
app/src/main/assets/zhuyin_dict.db using "McBopomofo gap-fill + Taiwan frequency
calibration" mode:

1. Preserves EVERY existing valid entry in zhuyin_dict.db (never wipes the DB).
2. Adds missing Traditional Chinese phrases from McBopomofo (BPMFMappings.txt +
   phrase.occ, occ >= 1) in exact zhuyin_dict.db format (reading, base_reading,
   HTC_11 grid_code, first_char, calibrated freq).
3. Calibrates under-ranked overlapping modern Taiwan words using McBopomofo's
   Taiwan corpus frequency scaled by the empirical median ratio (22.6x) with
   bounded ceilings so long-sentence segmentation & bigram/trigram/neural balance
   stay intact.
4. Ensures high-frequency modern Taiwan everyday/tech phrases that postdate
   phrase.occ (e.g. 優化 ㄧㄡㄏㄨㄚˋ, 刷機 ㄕㄨㄚㄐㄧ, 順暢度 ㄕㄨㄣˋㄔㄤˋㄉㄨˋ,
   介面 ㄐㄧㄝˋㄇㄧㄢˋ, 雲端, 備份, 演算法, etc.) are present with calibrated
   weights on the exact same zhuyin_dict.db scale.

Usage:
  python3 scripts/merge_mcbopomofo.py [--db app/src/main/assets/zhuyin_dict.db] \
      [--mcb-dir /path/to/mcbopomofo_data]
"""

from __future__ import annotations

import argparse
import shutil
import sqlite3
import subprocess
import tempfile
import urllib.request
from pathlib import Path

RAW_BASE_URL = (
    "https://raw.githubusercontent.com/openvanilla/McBopomofo/master/Source/Data"
)
REQUIRED_FILES = ("BPMFMappings.txt", "phrase.occ")

# Exact HTC / TouchPal 11-group encoding matching scripts/build_zhuyin_dict.py
HTC_11_CHAR_TO_KEY: dict[str, str] = {
    ch: key
    for key, chars in [
        ("0", "ㄅㄉㄚ"),
        ("1", "ㄍㄐㄞ"),
        ("2", "ㄓㄗㄢㄦ"),
        ("3", "ㄆㄊㄛ"),
        ("4", "ㄎㄑㄟ"),
        ("5", "ㄔㄘㄣㄧ"),
        ("6", "ㄇㄋㄜ"),
        ("7", "ㄏㄒㄠㄡ"),
        ("8", "ㄕㄙㄤㄨ"),
        ("9", "ㄈㄌㄝ"),
        ("A", "ㄖㄥㄩ"),
    ]
    for ch in chars
}
BOPOMOFO_SYMBOLS = set(HTC_11_CHAR_TO_KEY.keys())
TONE_CHARS = set("ˊˇˋ˙ˉ")
VALID_READING_CHARS = BOPOMOFO_SYMBOLS | TONE_CHARS

# Empirical median ratio db_freq / mcb_occ across overlapping 2+ char entries (22.58)
MCB_FREQ_SCALE = 22.6
MIN_NEW_WORD_FREQ = 80
MAX_NEW_WORD_FREQ = 55_000
MAX_CALIBRATED_FREQ = 65_000
MIN_OVERLAP_MCB_OCC = 15

# Modern Taiwan tech & daily terms curated on the exact zhuyin_dict.db scale
# (all well below core top words like 什麼 360k / 你好 350k).
MODERN_TAIWAN_SUPPLEMENT: list[tuple[str, str, int]] = [
    ("優化", "ㄧㄡㄏㄨㄚˋ", 28_000),
    ("刷機", "ㄕㄨㄚㄐㄧ", 18_000),
    ("介面", "ㄐㄧㄝˋㄇㄧㄢˋ", 24_000),
    ("觸控", "ㄔㄨˋㄎㄨㄥˋ", 36_000),
    ("雲端", "ㄩㄣˊㄉㄨㄢ", 26_000),
    ("備份", "ㄅㄟˋㄈㄣˋ", 28_000),
    ("載具", "ㄗㄞˋㄐㄩˋ", 32_000),
    ("超商", "ㄔㄠㄕㄤ", 38_000),
    ("順暢", "ㄕㄨㄣˋㄔㄤˋ", 26_000),
    ("順暢度", "ㄕㄨㄣˋㄔㄤˋㄉㄨˋ", 22_000),
    ("截圖", "ㄐㄧㄝˊㄊㄨˊ", 28_000),
    ("演算法", "ㄧㄢˇㄙㄨㄢˋㄈㄚˇ", 22_000),
    ("防誤觸", "ㄈㄤˊㄨˋㄔㄨˋ", 18_000),
    ("閃退", "ㄕㄢˇㄊㄨㄟˋ", 20_000),
    ("當機", "ㄉㄤˋㄐㄧ", 24_000),
    ("輸入法", "ㄕㄨㄖㄨˋㄈㄚˇ", 34_000),
    ("九宮格", "ㄐㄧㄡˇㄍㄨㄥㄍㄜˊ", 26_000),
    ("全鍵盤", "ㄑㄩㄢˊㄐㄧㄢˋㄆㄢˊ", 20_000),
    ("表情符號", "ㄅㄧㄠˇㄑㄧㄥˊㄈㄨˊㄏㄠˋ", 22_000),
    ("貼圖", "ㄊㄧㄝㄊㄨˊ", 26_000),
    ("外送", "ㄨㄞˋㄙㄨㄥˋ", 28_000),
    ("取貨", "ㄑㄩˇㄏㄨㄛˋ", 26_000),
    ("蝦皮", "ㄒㄧㄚㄆㄧˊ", 28_000),
    ("好市多", "ㄏㄠˇㄕˋㄉㄨㄛ", 26_000),
    ("悠遊卡", "ㄧㄡㄧㄡˊㄎㄚˇ", 28_000),
    ("行動支付", "ㄒㄧㄥˊㄉㄨㄥˋㄓㄈㄨˋ", 20_000),
    ("轉帳", "ㄓㄨㄢˇㄓㄤˋ", 28_000),
    ("刷卡", "ㄕㄨㄚㄎㄚˇ", 28_000),
    ("內用", "ㄋㄟˋㄩㄥˋ", 24_000),
    ("外帶", "ㄨㄞˋㄉㄞˋ", 26_000),
    ("統編", "ㄊㄨㄥˇㄅㄧㄢ", 22_000),
    ("熱區", "ㄖㄜˋㄑㄩ", 18_000),
    ("手勢", "ㄕㄡˇㄕˋ", 24_000),
    ("解鎖", "ㄐㄧㄝˇㄙㄨㄛˇ", 24_000),
    ("深色模式", "ㄕㄣㄙㄜˋㄇㄛˊㄕˋ", 18_000),
    ("自動備份", "ㄗˋㄉㄨㄥˋㄅㄟˋㄈㄣˋ", 20_000),
    ("預判", "ㄩˋㄆㄢˋ", 22_000),
]


def is_cjk_word(word: str) -> bool:
    if not (2 <= len(word) <= 8):
        return False
    for ch in word:
        cp = ord(ch)
        if not (
            0x4E00 <= cp <= 0x9FFF
            or 0x3400 <= cp <= 0x4DBF
            or 0xF900 <= cp <= 0xFAFF
        ):
            return False
    return True


def strip_tones(reading: str) -> str:
    return "".join(ch for ch in reading if ch not in TONE_CHARS)


def encode_htc11(base_reading: str) -> str:
    return "".join(HTC_11_CHAR_TO_KEY.get(ch, "") for ch in base_reading)


INITIALS_SET = set("ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙ")
MEDIALS_SET = set("ㄧㄨㄩ")
FINALS_SET = set("ㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ")


def _symbol_class_rank(ch: str) -> int:
    if ch in INITIALS_SET:
        return 0
    if ch in MEDIALS_SET:
        return 1
    if ch in FINALS_SET:
        return 2
    return -1


def compute_initials_reading(word: str, reading: str) -> str:
    """Matches ZhuyinEngine.splitSyllables + SqliteDictStore.initialsOf."""
    expected = len(word)
    n = len(reading)
    if expected <= 0 or n == 0:
        return ""
    initials: list[str] = []

    def backtrack(pos: int, remaining: int) -> bool:
        if remaining == 0:
            return pos == n
        if pos >= n:
            return False
        max_end = pos
        last_rank = -1
        while max_end < n and max_end - pos < 3:
            rank = _symbol_class_rank(reading[max_end])
            if rank <= last_rank:
                break
            last_rank = rank
            max_end += 1
        if max_end == pos:
            return False
        for end in range(max_end, pos, -1):
            has_tone = end < n and reading[end] in TONE_CHARS
            next_pos = end + 1 if has_tone else end
            if not has_tone and next_pos < n and reading[next_pos] in TONE_CHARS:
                continue
            initials.append(reading[pos])
            if backtrack(next_pos, remaining - 1):
                return True
            initials.pop()
        return False

    return "".join(initials) if backtrack(0, expected) else ""


def ensure_mcb_files(mcb_dir: Path) -> None:
    mcb_dir.mkdir(parents=True, exist_ok=True)
    for fname in REQUIRED_FILES:
        target = mcb_dir / fname
        if target.exists() and target.stat().st_size > 0:
            continue
        url = f"{RAW_BASE_URL}/{fname}"
        try:
            with urllib.request.urlopen(url, timeout=30) as resp:
                target.write_bytes(resp.read())
            continue
        except Exception:
            pass
        # Fallback to gh CLI if direct raw.githubusercontent.com is blocked
        gh = shutil.which("gh")
        if gh:
            res = subprocess.run(
                [
                    gh,
                    "api",
                    f"repos/openvanilla/McBopomofo/contents/Source/Data/{fname}",
                    "-H",
                    "Accept: application/vnd.github.raw",
                ],
                check=True,
                capture_output=True,
            )
            target.write_bytes(res.stdout)
        else:
            raise RuntimeError(f"Failed to download McBopomofo {fname} from {url}")


def load_mcbopomofo(mcb_dir: Path) -> tuple[dict[str, int], list[tuple[str, str]]]:
    occ: dict[str, int] = {}
    for line in (mcb_dir / "phrase.occ").read_text("utf-8").splitlines():
        parts = line.strip().split()
        if len(parts) == 2 and parts[1].isdigit():
            occ[parts[0]] = int(parts[1])

    pairs: list[tuple[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for line in (mcb_dir / "BPMFMappings.txt").read_text("utf-8").splitlines():
        parts = line.strip().split()
        if len(parts) < 2:
            continue
        word = parts[0]
        if not is_cjk_word(word):
            continue
        syllables = parts[1:]
        if len(syllables) != len(word):
            continue
        reading = "".join(syllables)
        if not reading or any(ch not in VALID_READING_CHARS for ch in reading):
            continue
        base = strip_tones(reading)
        if not base or len(encode_htc11(base)) != len(base):
            continue
        key = (word, reading)
        if key not in seen:
            seen.add(key)
            pairs.append(key)
    return occ, pairs


def merge_into_sqlite(db_path: Path, mcb_dir: Path) -> dict[str, int]:
    ensure_mcb_files(mcb_dir)
    mcb_occ, mcb_pairs = load_mcbopomofo(mcb_dir)

    size_before = db_path.stat().st_size
    conn = sqlite3.connect(str(db_path))
    try:
        cur = conn.cursor()
        existing_rows: dict[tuple[str, str], tuple[int, int]] = {}
        existing_words: set[str] = set()
        for row_id, word, reading, freq in cur.execute(
            "SELECT id, word, reading, freq FROM entries"
        ):
            existing_rows[(word, reading)] = (row_id, freq)
            existing_words.add(word)
        count_before = len(existing_rows)

        # Group McBopomofo readings per word so multi-reading words don't inflate rare readings
        mcb_readings_per_word: dict[str, list[str]] = {}
        for word, reading in mcb_pairs:
            mcb_readings_per_word.setdefault(word, []).append(reading)

        inserts: list[tuple[str, str, str, str, str, int]] = []
        updates: list[tuple[int, int]] = []
        added_mcb = 0
        calibrated_mcb = 0

        # 1. McBopomofo gap-fill (brand-new words with occ >= 1) + overlap calibration
        for word, reading in mcb_pairs:
            occ = mcb_occ.get(word, 0)
            key = (word, reading)
            if key not in existing_rows:
                # Only add genuinely missing words (never inject rare alternate literary
                # readings like 大家 ㄉㄚˋㄍㄨ for words already present in zhuyin_dict.db)
                if word in existing_words or occ < 1:
                    continue
                readings_count = len(mcb_readings_per_word[word])
                scaled = int(round((occ / readings_count) * MCB_FREQ_SCALE))
                freq = max(MIN_NEW_WORD_FREQ, min(MAX_NEW_WORD_FREQ, scaled))
                base = strip_tones(reading)
                grid = encode_htc11(base)
                inserts.append((word, reading, base, grid, word[0], freq))
                existing_rows[key] = (-1, freq)
                added_mcb += 1
            else:
                # Calibrate under-ranked overlapping modern Taiwan words when McBopomofo
                # has strong evidence (occ >= MIN_OVERLAP_MCB_OCC) and only 1 primary reading
                if occ < MIN_OVERLAP_MCB_OCC or len(mcb_readings_per_word[word]) > 2:
                    continue
                row_id, cur_freq = existing_rows[key]
                target_freq = min(MAX_CALIBRATED_FREQ, int(round(occ * MCB_FREQ_SCALE)))
                # Only lift genuinely under-ranked entries (cur_freq < 35,000 and < target)
                if cur_freq < 35_000 and target_freq > cur_freq * 1.25:
                    updates.append((target_freq, row_id))
                    existing_rows[key] = (row_id, target_freq)
                    calibrated_mcb += 1

        # 2. Modern Taiwan tech/daily supplement (idempotent upsert by max freq)
        added_modern = 0
        calibrated_modern = 0
        for word, reading, min_freq in MODERN_TAIWAN_SUPPLEMENT:
            key = (word, reading)
            base = strip_tones(reading)
            grid = encode_htc11(base)
            if key not in existing_rows:
                inserts.append((word, reading, base, grid, word[0], min_freq))
                existing_rows[key] = (-1, min_freq)
                added_modern += 1
            else:
                row_id, cur_freq = existing_rows[key]
                if cur_freq < min_freq:
                    if row_id >= 0:
                        updates.append((min_freq, row_id))
                    else:
                        # Replace pending insert freq
                        inserts = [
                            (w, r, b, g, fc, min_freq if (w == word and r == reading) else f)
                            for (w, r, b, g, fc, f) in inserts
                        ]
                    existing_rows[key] = (row_id, min_freq)
                    calibrated_modern += 1

        cur.execute("BEGIN")
        if updates:
            cur.executemany("UPDATE entries SET freq = ? WHERE id = ?", updates)
        if inserts:
            cur.executemany(
                """
                INSERT INTO entries (word, reading, base_reading, grid_code, first_char, freq)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                inserts,
            )

        # Ensure initials_reading column + idx_initials_reading index are pre-built
        # directly inside zhuyin_dict.db so 41-key SuperZhuyin abbreviation (ㄋㄏ -> 你好)
        # works from millisecond 0 on fresh install with zero background race.
        cols = {row[1] for row in cur.execute("PRAGMA table_info(entries)")}
        if "initials_reading" not in cols:
            cur.execute("ALTER TABLE entries ADD COLUMN initials_reading TEXT")
        null_rows = cur.execute(
            "SELECT id, word, reading FROM entries WHERE initials_reading IS NULL"
        ).fetchall()
        if null_rows:
            init_updates = [
                (compute_initials_reading(w, r), row_id)
                for row_id, w, r in null_rows
            ]
            cur.executemany(
                "UPDATE entries SET initials_reading = ? WHERE id = ?",
                init_updates,
            )
        cur.execute(
            "CREATE INDEX IF NOT EXISTS idx_initials_reading "
            "ON entries(initials_reading, freq DESC)"
        )

        total_after = cur.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
        cur.execute("INSERT OR REPLACE INTO meta (key, value) VALUES ('version', '3')")
        cur.execute(
            "INSERT OR REPLACE INTO meta (key, value) VALUES ('count', ?)",
            (str(total_after),),
        )
        cur.execute(
            "INSERT OR REPLACE INTO meta (key, value) VALUES ('mcbopomofo_merged', '1')"
        )
        conn.commit()
        cur.execute("VACUUM")
        conn.commit()
    finally:
        conn.close()

    size_after = db_path.stat().st_size
    return {
        "count_before": count_before,
        "count_after": total_after,
        "added_mcb": added_mcb,
        "calibrated_mcb": calibrated_mcb,
        "added_modern": added_modern,
        "calibrated_modern": calibrated_modern,
        "size_before": size_before,
        "size_after": size_after,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Merge McBopomofo into zhuyin_dict.db")
    parser.add_argument(
        "--db",
        type=Path,
        default=Path("app/src/main/assets/zhuyin_dict.db"),
        help="Path to zhuyin_dict.db",
    )
    parser.add_argument(
        "--mcb-dir",
        type=Path,
        default=None,
        help="Optional local cache directory containing BPMFMappings.txt and phrase.occ",
    )
    args = parser.parse_args()

    if args.mcb_dir is not None:
        stats = merge_into_sqlite(args.db, args.mcb_dir)
    else:
        with tempfile.TemporaryDirectory(prefix="mcbopomofo_") as tmp:
            stats = merge_into_sqlite(args.db, Path(tmp))

    print(
        f"McBopomofo merge complete: "
        f"{stats['count_before']} -> {stats['count_after']} entries "
        f"(+{stats['added_mcb']} McBopomofo, +{stats['added_modern']} modern Taiwan; "
        f"calibrated {stats['calibrated_mcb']} McBopomofo + {stats['calibrated_modern']} modern)"
    )
    print(
        f"DB size: {stats['size_before'] / (1024 * 1024):.2f} MB -> "
        f"{stats['size_after'] / (1024 * 1024):.2f} MB"
    )


if __name__ == "__main__":
    main()

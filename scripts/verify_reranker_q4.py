#!/usr/bin/env python3
"""
Verifies the bundled 0c D512-Q4 ONNX reranker (`app/src/main/assets/reranker/`)
against the 3 official reference test cases using ONNX Runtime CPU.
"""

import json
import sys
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort


def main() -> int:
    model_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("app/src/main/assets/reranker")
    manifest = json.loads((model_dir / "manifest.json").read_text(encoding="utf-8"))
    vocab = json.loads((model_dir / "vocab.json").read_text(encoding="utf-8"))

    chars = {c: i + 8 for i, c in enumerate(vocab["characters"])}
    bases = {b: i + 2 for i, b in enumerate(vocab["bases"])}
    tones = {"ˊ": 2, "ˇ": 3, "ˋ": 4, "˙": 5}
    neutral = set(manifest.get("neutral_tolerant_last", []))

    session = ort.InferenceSession(str(model_dir / "model.onnx"), providers=["CPUExecutionProvider"])
    expected_inputs = [
        "ids", "bases", "tones", "types", "positions",
        "mask", "proj_pos", "target_node", "target_ids",
    ]
    actual_inputs = [(inp.name, inp.type, inp.shape) for inp in session.get_inputs()]
    print(f"Model inputs: {actual_inputs}")
    actual_names = [inp[0] for inp in actual_inputs]
    assert set(expected_inputs).issubset(set(actual_names)), f"Missing inputs: {set(expected_inputs) - set(actual_names)}"

    def encode_syl(s: str):
        if s.endswith("?"):
            return bases[s[:-1]], 0
        base = s[:-1] if s[-1] in tones else s
        return bases[base], tones.get(s[-1], 1)

    def log_prob(context: str, reading: list[str], candidate: str) -> float:
        head = [1] + [chars.get(c, 4) for c in context[-64:]] + [2]
        sounds = [encode_syl(s) for s in reading]
        cand = [chars[c] for c in candidate]
        n, out = len(cand), len(head) + len(sounds)
        ids = head + [0] * n + [3] + cand[:-1]
        b_arr = [0] * len(head) + [b for b, _ in sounds] + [0] * n
        t_arr = [0] * len(head) + [t for _, t in sounds] + [0] * n
        ty_arr = [0] * len(head) + [1] * n + [0] + [2] * (n - 1)
        L = len(ids)
        row = lambda x: np.array([x], dtype=np.int64)
        feeds = {
            "ids": row(ids),
            "bases": row(b_arr),
            "tones": row(t_arr),
            "types": row(ty_arr),
            "positions": row(list(range(L))),
            "mask": np.tril(np.ones((L, L), dtype=bool))[None, None],
            "proj_pos": np.arange(out, L, dtype=np.int64),
            "target_node": row(list(range(n))),
            "target_ids": row([x - 6 for x in cand]),
        }
        return float(session.run(["scores"], feeds)[0][0])

    def score(context: str, reading: list[str], candidate: str) -> float:
        s = log_prob(context, reading, candidate)
        last = reading[-1]
        if last.endswith("?"):
            return s
        base = last[:-1] if last[-1] in tones else last
        if base in neutral and not last.endswith("˙"):
            s = max(s, log_prob(context, reading[:-1] + [base + "˙"], candidate))
        return s

    cases = [
        ("今天天氣很好我們去", ["ㄍㄨㄥ", "ㄩㄢˊ"], "公園", "公元"),
        ("下週就是", ["ㄑㄧ?", "ㄓㄨㄥ?", "ㄎㄠ?"], "期中考", "其中考"),
        ("這家餐廳的", ["ㄘㄞ?", "ㄏㄣˇ", "ㄏㄠ?", "ㄔ"], "菜很好吃", "才很好吃"),
    ]

    for ctx, reading, expected, distractor in cases:
        t0 = time.perf_counter()
        s_exp = score(ctx, reading, expected)
        s_dis = score(ctx, reading, distractor)
        ms = (time.perf_counter() - t0) * 1000.0
        print(f"[OK] '{ctx}' + {reading}: {expected} ({s_exp:.3f}) vs {distractor} ({s_dis:.3f}) [{ms:.1f}ms]")
        assert s_exp > s_dis, f"Expected {expected} ({s_exp}) > {distractor} ({s_dis})"

    # Phase 3.1: 9-grid cross-reading disambiguation (each candidate scored against its OWN reading)
    t0 = time.perf_counter()
    s_weather = score("今天外面", ["ㄊㄧㄢ?", "ㄑㄧ?"], "天氣")
    s_appliance = score("今天外面", ["ㄉㄧㄢ?", "ㄑㄧ?"], "電器")
    ms = (time.perf_counter() - t0) * 1000.0
    print(f"[OK] Cross-reading '今天外面': 天氣 ({s_weather:.3f}) vs 電器 ({s_appliance:.3f}) [{ms:.1f}ms]")
    assert s_weather > s_appliance, f"Expected 天氣 ({s_weather}) > 電器 ({s_appliance})"

    print("All official + cross-reading 0c D512-Q4 cases PASSED!")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

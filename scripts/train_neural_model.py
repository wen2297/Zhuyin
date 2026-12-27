#!/usr/bin/env python3
"""Train the on-device neural reranking model (embedding LM) and build the
held-out eval set.

Data (both legally distributable, see NOTICE.md):
- Tatoeba Chinese sentences (CC BY 2.0 FR):
  https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2
- libchewing-data chewing_v4 bigram statistics (CC BY 4.0) via
  0c-ime-data release bigram-20261019
  (https://github.com/0c-biggo/0c-ime-data/releases/tag/bigram-20261019,
  asset 0c-ime-bigram-20261019.tar.xz, file bigram/chewing-v4.tsv).
  If --chewing is omitted/missing, falls back to the shipped
  app/src/main/assets/bigrams*.tsv pairs (same chewing_v4 derivation).

Held-out protocol: eval/sentences_v2.txt sentences are sampled from Tatoeba
(build-eval subcommand) and EXCLUDED from Tatoeba training pairs by exact
normalized-text match, so v2 numbers are not inflated by memorization.
eval/sentences.txt sentences are excluded the same way. Eval words may
still enter the model vocabulary (they are dictionary words; only the
sentences/transitions are held out).

Usage:
    # 1. build held-out eval set (deterministic, seed 42)
    python3 scripts/train_neural_model.py build-eval \
        --tatoeba /path/cmn_sentences.tsv.bz2 --count 3000 \
        --out eval/sentences_v2.txt

    # 2. train + quantize + export assets (default vocab 32000, dim 48;
    #    dim 96 measured worse at this data scale, see eval/README.md)
    python3 scripts/train_neural_model.py train \
        --tatoeba /path/cmn_sentences.tsv.bz2 \
        --chewing /path/chewing-v4.tsv \
        --vocab-size 32000 --dim 48 --epochs 6 \
        --out-dir app/src/main/assets \
        --patch-kt app/src/main/java/com/zhuyin9grid/ime/NeuralModel.kt

Export: int8 per-matrix scale, assets/model_vocab.tsv + model_emb_*.b64
(base64 of context||candidate int8 bytes, each file < 900 KB) +
model_meta.json (dim/scales for scripts/eval_decoder.py). --patch-kt syncs
DIM / CONTEXT_SCALE / CANDIDATE_SCALE / EMB_ASSETS constants in
NeuralModel.kt; comments there still need a human update.
"""
from __future__ import annotations

import argparse
import base64
import bz2
import json
import random
import re
import sqlite3
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app/src/main/assets"
DB = ASSETS / "zhuyin_dict.db"

# Heuristic simplified-only character filter for the eval set (Taiwan typing
# is Traditional; Tatoeba cmn mixes both). Not exhaustive: a few simplified
# sentences may slip through and a few Traditional ones are dropped.
SIMPLIFIED_ONLY = set(
    "么这们为国时过还进远运边达选适逻邓郑邮邻释钟铁银铜钱钻针钓钩钮钞锋锐错锦键锯锤锥锡锣"
    "语说读谁课调谈请谢证识试诗话该详询记讲许论设访评词译诚误诱"
    "头买卖实现点热爱听见观觉乐长门问间开关闻阅队阳阴阶际陆陈险随难雾静韩页顶项顺须顾顿预领频题颜风飞饭饮馆马验骑骗鱼鸟鸡鸭鹅龙龟"
    "车东书产亲亿仅从仓仪价众优会伞伟传伤伦伪体余佣来对将尔尘尝团园围图圆圣场坏块坚坛坝坟坠垄垒垦垫墙壮声壳处备复够夹夺奋奖奥妆妇妈娄娇娱婶婴个"
    "厂厅历厉压厌厕厦厨双发变叙叠叶号叹启吴吕员响哑哗唤啧喷嚏嘱报执扩扫扬扰抚抛抠抢护担拟拢拥拦拧拨择挂挚挛捡换捣据掷掺揽搅摄摆摇摊敌敛数斋斗斩断无旧旷旱晋晒晓晕暂术朴机杀杂权条杨杰极构枢枣枪枫柜柠栅标栈栋栏树栖样梦桥桩检"
)
PUNCT_RE = re.compile(r"[\s，。！？、；：「」『』（）《》〈〉…—·.,!?;:'\"()\[\]{}~\-]")
CJK_RE = re.compile(r"^[\u4e00-\u9fff]+$")


def load_word_freq():
    con = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    wf = {}
    for w, f in con.execute("SELECT word, freq FROM entries"):
        wf[w] = max(wf.get(w, 0), f)
    return wf


def segment_longest(text, word_set, max_len=6):
    """Greedy longest-match segmentation; None if any char is uncovered."""
    out = []
    i = 0
    while i < len(text):
        found = None
        for length in range(min(max_len, len(text) - i), 0, -1):
            cand = text[i:i + length]
            if cand in word_set:
                found = cand
                break
        if found is None:
            return None
        out.append(found)
        i += len(found)
    return out


def iter_tatoeba(path):
    opener = bz2.open if str(path).endswith(".bz2") else open
    with opener(path, "rt", encoding="utf-8") as fh:
        for line in fh:
            parts = line.rstrip("\n").split("\t")
            if len(parts) >= 3:
                yield parts[0], parts[2]


def normalize(text):
    return PUNCT_RE.sub("", text)


def held_out_texts(eval_files):
    texts = set()
    for path in eval_files:
        if path and Path(path).exists():
            for line in Path(path).read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if line and not line.startswith("#"):
                    texts.add("".join(line.split()))
    return texts


def build_eval(args):
    wf = load_word_freq()
    word_set = set(wf)
    old = held_out_texts([ROOT / "eval/sentences.txt"])
    seen = set()
    candidates = []
    stats = {"total": 0, "non_cjk": 0, "simplified": 0, "length": 0,
             "dup_or_old": 0, "unsegmentable": 0, "token_count": 0,
             "single_char_heavy": 0, "rare_word": 0}
    for sent_id, raw in iter_tatoeba(args.tatoeba):
        stats["total"] += 1
        text = normalize(raw)
        if not text or not CJK_RE.match(text):
            stats["non_cjk"] += 1
            continue
        if any(ch in SIMPLIFIED_ONLY for ch in text):
            stats["simplified"] += 1
            continue
        if not (5 <= len(text) <= 16):
            stats["length"] += 1
            continue
        if text in seen or text in old:
            stats["dup_or_old"] += 1
            continue
        toks = segment_longest(text, word_set)
        if toks is None:
            stats["unsegmentable"] += 1
            continue
        if not (3 <= len(toks) <= 8):
            stats["token_count"] += 1
            continue
        multi = sum(len(t) for t in toks if len(t) >= 2) / len(text)
        if multi < 0.5:
            stats["single_char_heavy"] += 1
            continue
        if min(wf[t] for t in toks) < 5:
            stats["rare_word"] += 1
            continue
        seen.add(text)
        candidates.append((sent_id, toks))
    print("filter stats:", stats)
    print(f"candidates: {len(candidates)}")
    rng = random.Random(args.seed)
    rng.shuffle(candidates)
    chosen = candidates[:args.count]
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8") as fh:
        fh.write("# eval/sentences_v2.txt - held-out Tatoeba eval set\n")
        fh.write("# Source: Tatoeba cmn sentences (CC BY 2.0 FR), "
                 "https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2\n")
        fh.write(f"# Built by scripts/train_neural_model.py build-eval "
                 f"(seed={args.seed}, count={len(chosen)}); filters: pure CJK, "
                 "5-16 chars, longest-match segmentable into dict words, "
                 "3-8 tokens, >=50% chars in multi-char tokens, token freq>=5, "
                 "simplified-only-char heuristic filter, deduped, disjoint "
                 "from eval/sentences.txt.\n")
        fh.write("# Held out: training excludes these sentences by exact "
                 "normalized-text match. Format: words space-separated.\n")
        fh.write("# Tatoeba ids: " + ",".join(sid for sid, _ in chosen) + "\n")
        for _, toks in chosen:
            fh.write(" ".join(toks) + "\n")
    print(f"wrote {len(chosen)} sentences to {out}")


def segment_vocab(text, idx, max_len=6):
    """Longest-match against model vocab, skipping OOV chars (training)."""
    out = []
    i = 0
    while i < len(text):
        found = None
        for length in range(min(max_len, len(text) - i), 0, -1):
            cand = text[i:i + length]
            if cand in idx:
                found = cand
                break
        if found:
            out.append(found)
            i += len(found)
        else:
            i += 1
    return out


def train(args):
    import numpy as np

    rng = np.random.default_rng(args.seed)
    wf = load_word_freq()
    vocab = [w for w, _ in sorted(wf.items(), key=lambda x: -x[1])[:args.vocab_size]]
    vocab_set = set(vocab)
    for eval_file in (ROOT / "eval/sentences.txt", ROOT / "eval/sentences_v2.txt"):
        if eval_file.exists():
            for line in eval_file.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if line and not line.startswith("#"):
                    for w in line.split():
                        if w not in vocab_set:
                            vocab.append(w)
                            vocab_set.add(w)
    idx = {w: i for i, w in enumerate(vocab)}
    vocab_size = len(vocab)
    print("vocab", vocab_size, "dim", args.dim)

    held_out = held_out_texts(
        [ROOT / "eval/sentences.txt", ROOT / "eval/sentences_v2.txt"])
    print(f"held-out sentences excluded from training: {len(held_out)}")

    pairs = []  # (prev_idx, next_idx, weight)
    used = excluded = 0
    for _sid, raw in iter_tatoeba(args.tatoeba):
        text = normalize(raw)
        if text in held_out:
            excluded += 1
            continue
        toks = segment_vocab(text, idx)
        if len(toks) >= 2:
            used += 1
        for a, b in zip(toks, toks[1:]):
            pairs.append((idx[a], idx[b], args.tatoeba_weight))
    print(f"tatoeba sentences used {used}, held-out excluded {excluded}, "
          f"pairs so far {len(pairs)}")

    chewing = Path(args.chewing) if args.chewing else None
    if chewing and chewing.exists():
        chew = 0
        with chewing.open(encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("#"):
                    continue
                parts = line.rstrip("\n").split("\t")
                if len(parts) != 3:
                    continue
                a, b, prob = parts
                if a in idx and b in idx:
                    prob = float(prob)
                    if prob >= args.chewing_min_prob:
                        pairs.append((idx[a], idx[b], min(8.0, prob * 400)))
                        chew += 1
        print(f"chewing-v4 pairs {chew}, total {len(pairs)}")
    else:
        print("chewing file not found; falling back to shipped "
              "assets/bigrams*.tsv pairs")
        chew = 0
        for tsv in sorted(ASSETS.glob("bigrams*.tsv")):
            for line in tsv.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                a, b, score = line.split("\t")
                if a in idx and b in idx:
                    pairs.append((idx[a], idx[b], int(score) / 100.0))
                    chew += 1
        print(f"fallback bigram pairs {chew}, total {len(pairs)}")

    pair_idx = np.array([(a, b) for a, b, _ in pairs], dtype=np.int32)
    weights = np.array([w for _, _, w in pairs], dtype=np.float32)
    dim = args.dim
    context = (rng.standard_normal((vocab_size, dim)) * 0.5 / np.sqrt(dim)).astype(np.float32)
    candidate = (rng.standard_normal((vocab_size, dim)) * 0.5 / np.sqrt(dim)).astype(np.float32)
    freq = np.array([wf.get(w, 100) for w in vocab], dtype=np.float64)
    neg_p = freq ** 0.75
    neg_p /= neg_p.sum()
    cum = np.cumsum(neg_p)

    def sample_neg(n):
        return np.searchsorted(cum, rng.random(n)).astype(np.int32)

    batch, neg_count = 4096, 5
    for epoch in range(args.epochs):
        lr = args.lr * (0.6 ** epoch)
        order = rng.permutation(len(pair_idx))
        tot = 0.0
        nb = 0
        for start in range(0, len(order), batch):
            sel = order[start:start + batch]
            a = pair_idx[sel, 0]
            b = pair_idx[sel, 1]
            w = weights[sel][:, None]
            negs = sample_neg(len(sel) * neg_count).reshape(len(sel), neg_count)
            ea = context[a]
            cb = candidate[b]
            pos = np.sum(ea * cb, axis=1)
            cn = candidate[negs]
            neg = np.einsum("bd,bnd->bn", ea, cn)
            gp = (1 / (1 + np.exp(pos))) * w[:, 0]
            gn = (1 / (1 + np.exp(-neg))) * w
            gea = -gp[:, None] * cb + np.einsum("bn,bnd->bd", gn, cn)
            gcb = -gp[:, None] * ea
            gcn = gn[:, :, None] * ea[:, None, :]
            if args.grad_clip > 0:
                # Elementwise clip: large pair weights x lr otherwise
                # occasionally explode dim96 embeddings (loss divergence).
                np.clip(gea, -args.grad_clip, args.grad_clip, out=gea)
                np.clip(gcb, -args.grad_clip, args.grad_clip, out=gcb)
                np.clip(gcn, -args.grad_clip, args.grad_clip, out=gcn)
            np.add.at(context, a, -lr * gea)
            np.add.at(candidate, b, -lr * gcb)
            np.add.at(candidate, negs.ravel(), (-lr * gcn).reshape(-1, dim))
            tot += float(np.mean(np.logaddexp(0, -pos)))
            nb += 1
        print(f"epoch {epoch} lr={lr:.4f} posloss={tot / nb:.4f}", flush=True)

    for word in ["今天", "我", "謝謝", "嘉義"]:
        if word in idx:
            sims = candidate @ context[idx[word]]
            top = np.argsort(-sims)[:8]
            print(word, [vocab[i] for i in top])

    if args.save_float:
        np.savez(args.save_float, context=context, candidate=candidate,
                 vocab=np.array(vocab))
        print(f"saved float embeddings to {args.save_float}")
    if args.export_norm > 0:
        # Row-normalize to a fixed L2 norm before quantization: removes
        # per-word norm outliers that otherwise crush int8 resolution
        # for the rest of the matrix (score becomes scaled cosine).
        for matrix in (context, candidate):
            norms = np.linalg.norm(matrix, axis=1, keepdims=True)
            norms[norms == 0] = 1.0
            matrix *= (args.export_norm / norms).astype(np.float32)
        print(f"row-normalized embeddings to L2 norm {args.export_norm}")

    # Int8 quantization, per-matrix scale.
    def quantize(matrix):
        scale = float(np.abs(matrix).max()) / 127.0
        quantized = np.clip(np.round(matrix / scale), -127, 127).astype(np.int8)
        return quantized, scale

    context_q, context_scale = quantize(context)
    candidate_q, candidate_scale = quantize(candidate)
    raw = context_q.tobytes() + candidate_q.tobytes()
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale in out_dir.glob("model_emb_*.b64"):
        stale.unlink()
    # Each b64 file < 900 KB: raw chunk multiple of 3, b64 <= ~850 KB.
    chunk = 637_500
    emb_files = []
    for i in range(0, len(raw), chunk):
        name = f"model_emb_{len(emb_files) + 1}.b64"
        encoded = base64.b64encode(raw[i:i + chunk]).decode("ascii")
        (out_dir / name).write_text(encoded, encoding="ascii")
        emb_files.append(name)
        print(name, len(encoded), "bytes")
    (out_dir / "model_vocab.tsv").write_text(
        "\n".join(vocab) + "\n", encoding="utf-8")
    meta = {
        "dim": dim,
        "vocab_size": vocab_size,
        "context_scale": context_scale,
        "candidate_scale": candidate_scale,
        "emb_files": emb_files,
        "held_out_eval_files": ["eval/sentences.txt", "eval/sentences_v2.txt"],
        "training_data": "Tatoeba cmn (CC BY 2.0 FR) minus held-out eval "
                         "sentences + chewing_v4 bigram (CC BY 4.0) or "
                         "shipped bigrams*.tsv fallback",
    }
    (out_dir / "model_meta.json").write_text(
        json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"exported vocab={vocab_size} dim={dim} raw={len(raw)} bytes "
          f"context_scale={context_scale!r} candidate_scale={candidate_scale!r}")

    if args.patch_kt:
        patch_neural_model_kt(Path(args.patch_kt), dim, context_scale,
                              candidate_scale, emb_files)


def patch_neural_model_kt(path, dim, context_scale, candidate_scale, emb_files):
    text = path.read_text(encoding="utf-8")
    assets_list = ", ".join(f'"{name}"' for name in emb_files)
    text, n1 = re.subn(
        r"private val EMB_ASSETS = listOf\([^)]*\)",
        f"private val EMB_ASSETS = listOf({assets_list})", text)
    text, n2 = re.subn(r"private const val DIM = \d+",
                       f"private const val DIM = {dim}", text)
    text, n3 = re.subn(r"private const val CONTEXT_SCALE = [0-9.eE+-]+f",
                       f"private const val CONTEXT_SCALE = {context_scale!r}f", text)
    text, n4 = re.subn(r"private const val CANDIDATE_SCALE = [0-9.eE+-]+f",
                       f"private const val CANDIDATE_SCALE = {candidate_scale!r}f", text)
    assert (n1, n2, n3, n4) == (1, 1, 1, 1), (n1, n2, n3, n4)
    path.write_text(text, encoding="utf-8")
    print(f"patched constants in {path} (update its comments manually)")


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="command", required=True)

    build = sub.add_parser("build-eval", help="build held-out eval/sentences_v2.txt")
    build.add_argument("--tatoeba", required=True)
    build.add_argument("--count", type=int, default=3000)
    build.add_argument("--seed", type=int, default=42)
    build.add_argument("--out", default=str(ROOT / "eval/sentences_v2.txt"))

    tr = sub.add_parser("train", help="train + quantize + export model assets")
    tr.add_argument("--tatoeba", required=True)
    tr.add_argument("--chewing", default=None,
                    help="chewing-v4.tsv path; omit to fall back to shipped bigrams*.tsv")
    tr.add_argument("--vocab-size", type=int, default=32000)
    tr.add_argument("--dim", type=int, default=48)
    tr.add_argument("--epochs", type=int, default=6)
    tr.add_argument("--seed", type=int, default=42)
    tr.add_argument("--out-dir", default=str(ASSETS))
    tr.add_argument("--lr", type=float, default=0.05)
    tr.add_argument("--grad-clip", type=float, default=0.0,
                    help="elementwise gradient clip (0=off); needed to "
                         "stabilize dim96 training")
    tr.add_argument("--tatoeba-weight", type=float, default=4.0)
    tr.add_argument("--chewing-min-prob", type=float, default=3e-4)
    tr.add_argument("--save-float", default=None,
                    help="also save float embeddings npz here (debugging)")
    tr.add_argument("--export-norm", type=float, default=0.0,
                    help="if >0, row-normalize embeddings to this L2 norm "
                         "before int8 quantization")
    tr.add_argument("--patch-kt", default=None,
                    help="NeuralModel.kt path to sync DIM/scales/EMB_ASSETS")

    args = ap.parse_args()
    if args.command == "build-eval":
        build_eval(args)
    else:
        train(args)


if __name__ == "__main__":
    main()

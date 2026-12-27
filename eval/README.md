# Eval sets

Two eval sets; numbers are **not comparable across sets** (different
difficulty/length). Always state which set a number came from.

## sentences.txt (481, hand-written)

Short everyday sentences, words space-separated. Historical reference:
corpus bigram only 57.8% top-1, + neural x0.2 = 62.0% (as recorded when
the dim48/16k model shipped). Re-running with the integrated
`scripts/eval_decoder.py` (loads all `bigrams*.tsv`, 300k pairs, plus the
neural model) gives bigram-only 57.6% and +neural x0.2 62.2% for the old
model; the small delta vs the recorded numbers is dict/asset drift since.

## sentences_v2.txt (3000, held-out Tatoeba)

Real sentences sampled from Tatoeba Chinese (`cmn`) sentences
(CC BY 2.0 FR,
https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2;
89,567 sentences in the export used). Built deterministically (seed 42)
by `scripts/train_neural_model.py build-eval`:

- punctuation stripped; pure CJK only (no Latin/digits);
- 5-16 chars, 3-8 tokens;
- fully segmentable by greedy longest match (max 6 chars) into dictionary
  words from `zhuyin_dict.db`; unsegmentable sentences dropped;
- at least 50% of chars inside multi-char tokens; every token freq >= 5;
- heuristic simplified-only-character filter (Taiwan typing is
  Traditional; Tatoeba mixes both) - not exhaustive;
- deduplicated and disjoint from `sentences.txt`.
- 32,119 candidates passed the filters; 3,000 sampled. Tatoeba sentence
  ids are recorded in the file header.

Held-out protocol: `train` excludes these sentences (and `sentences.txt`)
from Tatoeba training pairs by exact normalized-text match, so v2 scores
for models trained after this protocol are not memorization-inflated.
Caveat: the previously shipped dim48/16k model was trained on *all*
Tatoeba sentences including these 3,000, so its v2 score is inflated and
not a fair comparison against held-out models. Eval words may still be in
the model vocabulary (dictionary words); only sentences/transitions are
held out.

## Running

```sh
python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt --bigram-weight 0 --neural-weight 0  # no LM
python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt --neural-weight 0                    # bigram only
python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt                                      # shipped params
python3 scripts/eval_decoder.py --sentences eval/sentences_v2.txt --sweep-neural
python3 scripts/eval_decoder.py --model-dir /tmp/old_model --sentences eval/sentences_v2.txt           # other model
```

## Results (top-1, bonus=0, bigram weight=1.0, neural weight=0.2)

### sentences_v2.txt (3000)

| config | top-1 |
|---|---|
| no LM (unigram only) | 490/3000 = 16.3% |
| + corpus bigram | 678/3000 = 22.6% |
| + old neural dim48/16k (trained on these sentences, inflated) | 945/3000 = 31.5% |
| + held-out retrain dim48/17.3k vocab | 882/3000 = 29.4% |
| + held-out neural dim48/32,658 vocab (shipped) | 923/3000 = 30.8% |

### sentences.txt (481, regression)

| config | top-1 |
|---|---|
| no LM | 227/481 = 47.2% |
| + corpus bigram | 277/481 = 57.6% |
| + old neural dim48/16k | 299/481 = 62.2% |
| + held-out retrain dim48/17.3k vocab | 294/481 = 61.1% |
| + held-out neural dim48/32,658 vocab (shipped) | 923/3000 = 30.8% |

## Latency

`eval/bench_neural_dot.c` is a desktop x86-64 C loop mirroring the Kotlin
int8 dot product (not an on-device measurement): old dim48/vocab16k ~0.022 us/candidate, shipped dim48/vocab32,658
~0.022 us/candidate (same dim, vocab size does not affect the dot),
dim96 would be ~0.041 us/candidate (~1.9x). `eval_decoder.py
--bench-neural` gives a pure-Python upper bound (~10-13 us dim48,
~17 us dim96 on the same desktop).

## Model size ablation (held-out training, neural weight 0.2)

Vocab expansion helped, dim 96 consistently hurt at this data scale
(4.68M training pairs), across lr 0.02/0.05, grad clipping and
row-normalized export; the shipped model is therefore vocab 32,658 /
dim 48, not dim 96.

| model (held-out) | sentences_v2 | sentences.txt |
|---|---|---|
| dim48, vocab 17,318 | 882/3000 = 29.4% | 294/481 = 61.1% |
| **dim48, vocab 32,658 (shipped)** | **923/3000 = 30.8%** | **303/481 = 63.0%** |
| dim64, vocab 32,658 | 927/3000 = 30.9% | 283/481 = 58.8% |
| dim96, vocab 32,658 (lr 0.05) | 619/3000 = 20.6% | 248/481 = 51.6% |
| dim96, vocab 32,658 (lr 0.02, 8 epochs) | 656/3000 = 21.9% | 279/481 = 58.0% |
| dim96, vocab 32,658 (grad-clip 1.0, norm-2 export) | 671/3000 = 22.4% | 276/481 = 57.4% |

Shipped model assets: model_vocab.tsv (235 KB) + model_emb_1..5.b64
(831/831/831/831/762 KB, each < 900 KB) + model_meta.json; raw int8
embeddings 3,135,168 bytes. Previous model: vocab 16,013, 3 b64 files
(~668 KB each), raw 1,537,248 bytes.

Neural weight note: on sentences_v2 the shipped model keeps improving
up to weight 0.4 (33.2%) while sentences.txt peaks near 0.2-0.3
(63.0%/62.8%/62.4% at 0.2/0.3/0.4). NEURAL_WEIGHT lives in
ViterbiDecoder.kt; raising it to ~0.3 is worth considering, but that
change was out of scope for the model update and is not applied here.

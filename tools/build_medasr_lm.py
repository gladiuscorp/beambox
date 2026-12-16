#!/usr/bin/env python3
"""Shrink Google's MedASR 6-gram into a language model the phone can search with.

Greedy CTC picks every word piece from ~40 ms of audio on its own, so one weak
frame spells a word nobody has written. Google's answer is beam search against
the 6-gram in `lm_6.arpa.xz`, which is 704 MB of text. This keeps the part of
that model that matters most for spelling and writes it as a compact binary
asset that `MedAsrLanguageModel` reads.

Pruning is Stolcke's relative-entropy criterion: an n-gram goes when the model
barely changes without it. N-grams that lie inside a single word are weighted
up before that test, because they are what tells "belly" from "beely" and
"metoprolol" from "metoprolal", and a phone-sized model should keep them first.
Measured on synthetic dictation, the default keeps about 1M of 33.5M n-grams
and most of the full model's accuracy.

Layout, little-endian:

    magic     "MLM1"
    int32     order N, vocabulary V
    int32     count[n] for n = 1..N
    float32   probability levels [N][256], then backoff levels [N][256]
    order 1:  uint8 probability[V], uint8 backoff[V]   (indexed by piece id)
    order n:  int32 key[count]  sorted; key = index of the context in order
              n-1 * V + piece id
              uint8 probability[count]
              uint8 backoff[count]                     (orders below N only)

Scores are natural logs. Needs numpy.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import lzma
import math
import struct
import sys
from pathlib import Path

import numpy as np

BITS = 10  # packing width while building; piece ids stay below 1 << BITS
LEVELS = 256
LN10 = math.log(10.0)
WORD_START = "▁"


def log(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def pack(ids: list[int]) -> int:
    key = 0
    for i in ids:
        key = (key << BITS) | (i + 1)  # +1 keeps n-grams of different orders apart
    return key


def prefix_key(k: np.ndarray) -> np.ndarray:
    return k >> BITS


def suffix_key(k: np.ndarray, n: int) -> np.ndarray:
    return k & ((1 << (BITS * (n - 1))) - 1)


def last_token(k: np.ndarray) -> np.ndarray:
    return (k & ((1 << BITS) - 1)) - 1


def lookup(keys: np.ndarray, query: np.ndarray):
    i = np.minimum(np.searchsorted(keys, query), len(keys) - 1)
    return i, keys[i] == query


def read_arpa(path: Path, vocab: dict[str, int]):
    """Every n-gram as sorted packed keys with ln probabilities and backoffs.

    The acoustic model can only ever emit its own 512 pieces, so n-grams over
    anything else (a handful of symbols the n-gram corpus had) are dropped.
    """
    orders: dict[int, tuple[list, list, list]] = {}
    order = 0
    skipped = 0
    with lzma.open(path, "rt", encoding="utf-8") as source:
        for line in source:
            if line.startswith("\\"):
                if line.endswith("-grams:\n"):
                    order = int(line[1:].split("-")[0])
                    orders[order] = ([], [], [])
                    log(f"reading {order}-grams")
                continue
            if not order or line == "\n":
                continue
            fields = line.rstrip("\n").split("\t")
            try:
                ids = [vocab[token] for token in fields[1].split(" ")]
            except KeyError:
                skipped += 1
                continue
            keys, probs, backoffs = orders[order]
            keys.append(pack(ids))
            probs.append(float(fields[0]))
            backoffs.append(float(fields[2]) if len(fields) > 2 else 0.0)
    log(f"dropped {skipped} n-grams over symbols the model cannot emit")
    model = {}
    for n, (keys, probs, backoffs) in orders.items():
        k = np.array(keys, dtype=np.int64)
        o = np.argsort(k, kind="stable")
        model[n] = (
            k[o],
            np.array(probs, dtype=np.float64)[o] * LN10,
            np.array(backoffs, dtype=np.float64)[o] * LN10,
        )
    return model


def within_word(k: np.ndarray, n: int, opens: np.ndarray) -> np.ndarray:
    """True when every piece after the first continues the same word."""
    inside = np.ones(len(k), dtype=bool)
    for j in range(n - 1):
        inside &= ~opens[(k >> (BITS * j)) & ((1 << BITS) - 1)]
    return inside


def prune(model, theta: float, spelling_weight: float, opens: np.ndarray, bos: int):
    top = max(model)
    # Probability of each n-gram as a whole, which weights its context.
    joint = {}
    k1, p1, _ = model[1]
    j1 = p1.copy()
    j1[k1 == bos + 1] = math.log(1 / 40.0)  # about one sentence start per 40 pieces
    joint[1] = j1
    for n in range(2, top + 1):
        k, p, _ = model[n]
        idx, found = lookup(model[n - 1][0], prefix_key(k))
        if not found.all():
            raise ValueError(f"{n}-grams without their context")
        joint[n] = joint[n - 1][idx] + p

    keep = {n: np.ones(len(model[n][0]), dtype=bool) for n in model}
    needed = None
    for n in range(top, 1, -1):
        k, p, _ = model[n]
        context_keys = model[n - 1][0]
        ctx, _ = lookup(context_keys, prefix_key(k))
        suf, has_suffix = lookup(context_keys, suffix_key(k, n))
        q = np.where(has_suffix, model[n - 1][1][suf], 0.0)
        ep, eq = np.exp(p), np.exp(q)
        left = np.clip(1.0 - np.bincount(ctx, ep, len(context_keys)), 1e-12, None)[ctx]
        lower = np.clip(1.0 - np.bincount(ctx, eq, len(context_keys)), 1e-12, None)[ctx]
        alpha = left / lower
        alpha_without = (left + ep) / (lower + eq)
        # Stolcke (1998): how much the model's entropy grows without this n-gram.
        growth = -np.exp(joint[n - 1][ctx]) * (
            ep * (np.log(alpha_without) + q - p)
            + left * (np.log(alpha_without) - np.log(alpha))
        )
        growth = np.where(within_word(k, n, opens), growth * spelling_weight, growth)
        kept = (growth >= theta) | ~has_suffix
        if needed is not None:
            kept |= needed  # contexts of kept longer n-grams stay
        keep[n] = kept
        needed = np.zeros(len(context_keys), dtype=bool)
        needed[ctx[kept]] = True
        log(f"{n}-grams: kept {kept.sum():,} of {len(k):,}")
    return {n: (model[n][0][keep[n]], model[n][1][keep[n]]) for n in model}


def quantize(values: np.ndarray, exact_zero: bool):
    """256 evenly spaced levels, so no value moves by more than half a step.

    With [exact_zero], level 0 is exactly 0: most contexts have no children
    and must back off for free. Returns (levels, codes).
    """
    levels = np.zeros(LEVELS, dtype=np.float64)
    codes = np.zeros(len(values), dtype=np.uint8)
    base = 1 if exact_zero else 0
    nonzero = values != 0.0 if exact_zero else np.ones(len(values), dtype=bool)
    if not nonzero.any():
        return levels.astype(np.float32), codes
    low, high = values[nonzero].min(), values[nonzero].max()
    grid = np.linspace(low, high, LEVELS - base)
    levels[base:] = grid
    step = (high - low) / max(1, LEVELS - base - 1)
    position = np.rint((values[nonzero] - low) / step) if step > 0 else np.zeros(nonzero.sum())
    codes[nonzero] = (base + position).astype(np.uint8)
    return levels.astype(np.float32), codes


def build(pruned, unk_id: int):
    """Recompute every backoff so each context hands on exactly what it leaves over."""
    top = max(pruned)
    keys = {n: pruned[n][0] for n in pruned}
    probs = {n: pruned[n][1] for n in pruned}
    backoffs = {n: np.zeros(len(keys[n])) for n in pruned}
    unk_index, unk_found = lookup(keys[1], np.array([unk_id + 1]))
    assert unk_found[0], "the n-gram file has no <unk>"
    unk = float(probs[1][unk_index[0]])

    def score(n, query):
        out = np.empty(len(query))
        idx, found = lookup(keys[n], query)
        out[found] = probs[n][idx[found]]
        missing = ~found
        if missing.any():
            if n == 1:
                out[missing] = unk
            else:
                q = query[missing]
                cidx, cfound = lookup(keys[n - 1], prefix_key(q))
                out[missing] = np.where(cfound, backoffs[n - 1][cidx], 0.0) + score(n - 1, suffix_key(q, n))
        return out

    for n in range(2, top + 1):
        k = keys[n]
        ctx, found = lookup(keys[n - 1], prefix_key(k))
        assert found.all()
        lower = score(n - 1, suffix_key(k, n))
        size = len(keys[n - 1])
        left = np.clip(1.0 - np.bincount(ctx, np.exp(probs[n]), size), 1e-9, None)
        rest = np.clip(1.0 - np.bincount(ctx, np.exp(lower), size), 1e-9, None)
        has_children = np.bincount(ctx, minlength=size) > 0
        backoffs[n - 1] = np.where(has_children, np.log(left) - np.log(rest), 0.0)
    return keys, probs, backoffs, unk, score


def write(path: Path, keys, probs, backoffs, unk: float, vocab_size: int):
    top = max(keys)
    prob_levels, prob_codes, bow_levels, bow_codes = [], [], [], []
    for n in range(1, top + 1):
        lv, codes = quantize(probs[n], exact_zero=False)
        prob_levels.append(lv)
        prob_codes.append(codes)
        lv, codes = quantize(backoffs[n], exact_zero=True)
        bow_levels.append(lv)
        bow_codes.append(codes)

    # Order 1 is dense by piece id; a piece the n-grams never saw scores <unk>.
    dense_prob = np.zeros(vocab_size, dtype=np.uint8)
    dense_bow = np.zeros(vocab_size, dtype=np.uint8)
    unk_code = int(np.argmin(np.abs(prob_levels[0] - unk)))
    dense_prob[:] = unk_code
    ids = last_token(keys[1])
    dense_prob[ids] = prob_codes[0]
    dense_bow[ids] = bow_codes[0]

    # Keys index their context's position in the order below.
    index_keys = {}
    position_of = {1: None}
    for n in range(2, top + 1):
        if n == 2:
            ctx = last_token(prefix_key(keys[2]))
        else:
            ctx, found = lookup(keys[n - 1], prefix_key(keys[n]))
            assert found.all()
        compact = ctx.astype(np.int64) * vocab_size + last_token(keys[n])
        assert compact.max() < 2**31, "model too large for 32-bit keys"
        assert np.all(np.diff(compact) > 0), f"order {n} keys are not strictly increasing"
        index_keys[n] = compact.astype("<i4")

    counts = [vocab_size] + [len(keys[n]) for n in range(2, top + 1)]
    with path.open("wb") as out:
        out.write(b"MLM1")
        out.write(struct.pack("<ii", top, vocab_size))
        out.write(struct.pack(f"<{top}i", *counts))
        for lv in prob_levels:
            out.write(lv.astype("<f4").tobytes())
        for lv in bow_levels:
            out.write(lv.astype("<f4").tobytes())
        out.write(dense_prob.tobytes())
        out.write(dense_bow.tobytes())
        for n in range(2, top + 1):
            out.write(index_keys[n].tobytes())
            out.write(prob_codes[n - 1].tobytes())
            if n < top:
                out.write(bow_codes[n - 1].tobytes())
    return counts


def read_back(path: Path):
    """Parse the asset the way the phone does, for verification."""
    data = path.read_bytes()
    assert data[:4] == b"MLM1"
    top, vocab = struct.unpack_from("<ii", data, 4)
    counts = struct.unpack_from(f"<{top}i", data, 12)
    offset = 12 + 4 * top
    prob_levels = np.frombuffer(data, "<f4", LEVELS * top, offset).reshape(top, LEVELS)
    offset += 4 * LEVELS * top
    bow_levels = np.frombuffer(data, "<f4", LEVELS * top, offset).reshape(top, LEVELS)
    offset += 4 * LEVELS * top
    orders = {}
    p = np.frombuffer(data, np.uint8, vocab, offset)
    offset += vocab
    b = np.frombuffer(data, np.uint8, vocab, offset)
    offset += vocab
    orders[1] = (None, prob_levels[0][p], bow_levels[0][b])
    for n in range(2, top + 1):
        c = counts[n - 1]
        k = np.frombuffer(data, "<i4", c, offset)
        offset += 4 * c
        p = np.frombuffer(data, np.uint8, c, offset)
        offset += c
        if n < top:
            b = np.frombuffer(data, np.uint8, c, offset)
            offset += c
            bows = bow_levels[n - 1][b]
        else:
            bows = np.zeros(c, dtype=np.float32)
        orders[n] = (k, prob_levels[n - 1][p], bows)
    assert offset == len(data), f"{len(data) - offset} trailing bytes"
    return top, vocab, orders


def score_asset(asset, context: list[int], piece: int) -> float:
    """ln P(piece | context) under the written asset; mirrors MedAsrLanguageModel."""
    top, vocab, orders = asset
    context = context[-(top - 1):]
    backoff = 0.0
    for start in range(len(context) + 1):
        ctx = context[start:]
        index = -1
        for position, token in enumerate(ctx):
            if position == 0:
                index = token
                continue
            keys = orders[position + 1][0]
            i = int(np.searchsorted(keys, index * vocab + token))
            if i >= len(keys) or keys[i] != index * vocab + token:
                index = -2
                break
            index = i
        if index == -2:
            continue
        n = len(ctx) + 1
        if n == 1:
            return backoff + float(orders[1][1][piece])
        keys = orders[n][0]
        i = int(np.searchsorted(keys, index * vocab + piece))
        if i < len(keys) and keys[i] == index * vocab + piece:
            return backoff + float(orders[n][1][i])
        backoff += float(orders[n - 1][2][index])
    raise AssertionError("unreachable")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("arpa", type=Path, nargs="?", default=Path("models/google-medasr/lm_6.arpa.xz"))
    parser.add_argument("output", type=Path, nargs="?", default=Path("models/google-medasr/medasr-lm.bin"))
    parser.add_argument("--tokenizer", type=Path, default=Path("models/google-medasr/tokenizer.json"))
    parser.add_argument("--threshold", type=float, default=1e-7,
                        help="relative-entropy pruning threshold; lower keeps more")
    parser.add_argument("--spelling-weight", type=float, default=20.0,
                        help="how much more an n-gram inside one word is worth keeping")
    args = parser.parse_args()

    pieces = [p for p, _ in json.loads(args.tokenizer.read_text())["model"]["vocab"]]
    vocab = {p.replace(WORD_START, "#"): i for i, p in enumerate(pieces)}
    opens = np.zeros(1 << BITS, dtype=bool)
    for i, p in enumerate(pieces):
        opens[i + 1] = p.startswith(WORD_START)
    opens[vocab["</s>"] + 1] = True  # a sentence end closes a word too

    model = read_arpa(args.arpa.resolve(), vocab)
    pruned = prune(model, args.threshold, args.spelling_weight, opens, vocab["<s>"])
    del model
    keys, probs, backoffs, unk, score = build(pruned, vocab["<unk>"])
    counts = write(args.output.resolve(), keys, probs, backoffs, unk, len(pieces))

    # The asset must score what the pruned model scores, up to quantization.
    asset = read_back(args.output.resolve())
    rng = np.random.default_rng(20260926)
    top = max(keys)
    worst = 0.0
    for n in range(2, top + 1):
        sample = keys[n][rng.integers(0, len(keys[n]), 300)]
        for key in sample:
            ids, k = [], int(key)
            while k:
                ids.append((k & ((1 << BITS) - 1)) - 1)
                k >>= BITS
            ids.reverse()
            # The n-gram itself, and the same piece after an unseen first piece.
            for context in (ids[:-1], [vocab["<unk>"]] + ids[1:-1]):
                expected = float(score(len(context) + 1, np.array([pack(context + ids[-1:])]))[0]) \
                    if len(context) + 1 <= top else None
                actual = score_asset(asset, context, ids[-1])
                if expected is not None:
                    worst = max(worst, abs(expected - actual))
    # Up to one half-step per order a backoff chain passes through.
    assert worst < 0.2, f"asset disagrees with the model by {worst:.3f} nats"

    digest = hashlib.sha256(args.output.resolve().read_bytes()).hexdigest()
    size = args.output.resolve().stat().st_size
    log(f"n-grams per order: {counts}")
    print(f"Wrote {args.output} ({size} bytes, sha256={digest}); "
          f"largest quantization error {worst:.3f} nats")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Harvest MedASR's word list from Google's n-gram file into an Android asset.

Greedy CTC picks each word piece independently, so one bad frame spells a word
that does not exist ("beely" for "belly"). The phone repairs those by searching
the model's runner-up pieces for a spelling that is a real word — which needs a
list of real words, in this model's own medical vocabulary.

Google's `lm_6.arpa.xz` is a 6-gram over the same 512 pieces the model emits,
with `#` marking a word start where the tokenizer writes `▁`. Any n-gram that
contains a word start, some continuation pieces, and then the next word start
therefore spells one complete word. Scanning every n-gram collects the
vocabulary of the corpus MedASR was trained to transcribe, without shipping the
704 MB language model itself.

The asset is a flat sorted blob so the phone can binary-search prefixes without
building a trie at load:

    magic  "MLEX1"
    int32  word count
    int32  blob length
    bytes  lowercase words, UTF-8, concatenated, no separators
    int32  (count + 1) start offsets into the blob
    uint8  per-word rank: 0 is most frequent, 255 least
"""

from __future__ import annotations

import argparse
import hashlib
import lzma
import struct
from collections import Counter
from pathlib import Path

WORD_START = "#"
# Long enough to hold anything the repair can rebuild from eight frames of
# alternatives; longer strings are almost always two words run together.
MAX_WORD_LENGTH = 32
# macOS ships Webster's second edition here; any one-word-per-line file works.
DEFAULT_WORD_LIST = Path("/usr/share/dict/words")


def harvest(arpa_xz: Path, min_order: int) -> Counter[str]:
    """Count complete words appearing inside n-grams of order >= min_order."""
    counts: Counter[str] = Counter()
    order = 0
    with lzma.open(arpa_xz, "rt", encoding="utf-8", errors="replace") as source:
        for line in source:
            line = line.rstrip("\n")
            if line.startswith("\\") and line.endswith("-grams:"):
                order = int(line[1:].split("-")[0])
                continue
            if not line or line.startswith("\\") or order < min_order:
                continue
            fields = line.split("\t")
            if len(fields) < 2:
                continue

            word: list[str] = []
            for piece in fields[1].split(" "):
                if piece.startswith(WORD_START):
                    # The next word start closes whatever came before it, so
                    # only words with both boundaries inside this n-gram count.
                    if word:
                        counts[("".join(word))] += 1
                    word = [piece[1:]]
                elif piece in ("<s>", "</s>", "<unk>"):
                    if word and piece == "</s>":
                        counts[("".join(word))] += 1
                    word = []
                elif word:
                    word.append(piece)
    return counts


def keep(word: str) -> bool:
    if not 1 <= len(word) <= MAX_WORD_LENGTH:
        return False
    # Punctuation rides along as its own pieces; a word is something with
    # letters in it, optionally hyphenated or possessive.
    if not any(character.isalpha() for character in word):
        return False
    return all(character.isalpha() or character in "-'." for character in word)


def write_asset(
    counts: Counter[str], extra: list[Path], destination: Path
) -> tuple[int, int, int]:
    merged: Counter[str] = Counter()
    for word, count in counts.items():
        if keep(word):
            merged[word.lower()] += count

    ranked = [word for word, _ in merged.most_common()]
    rank_of = {word: index for index, word in enumerate(ranked)}

    # A plain English word list covers what 6-grams structurally cannot: with
    # only 512 pieces, a word like "hypertension" is seven pieces long and so
    # never fits inside one n-gram with the word boundary that would close it.
    # These rank last, so a word the corpus actually uses always wins.
    added = 0
    for path in extra:
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            word = line.strip().lower()
            if keep(word) and word not in merged:
                merged[word] = 0
                added += 1

    words = sorted(merged)
    blob = bytearray()
    offsets = [0]
    ranks = bytearray()
    for word in words:
        blob += word.encode("utf-8")
        offsets.append(len(blob))
        # Squash the rank onto a byte, keeping the ordering that matters most:
        # ties among rare words are unimportant, ties among common ones are not.
        # 255 means the word came only from the extra list, never the corpus.
        index = rank_of.get(word)
        ranks.append(
            255 if index is None else min(254, index * 255 // max(1, len(ranked)))
        )

    with destination.open("wb") as output:
        output.write(b"MLEX1")
        output.write(struct.pack("<ii", len(words), len(blob)))
        output.write(blob)
        output.write(struct.pack(f"<{len(offsets)}i", *offsets))
        output.write(ranks)
    return len(words), added, destination.stat().st_size


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "arpa", type=Path, nargs="?",
        default=Path("models/google-medasr/lm_6.arpa.xz"),
    )
    parser.add_argument(
        "output", type=Path, nargs="?",
        default=Path("models/google-medasr/medasr-lexicon.bin"),
    )
    parser.add_argument(
        "--min-order", type=int, default=3,
        help="skip short n-grams, which mostly repeat what longer ones contain",
    )
    parser.add_argument(
        "--extra-words", type=Path, nargs="*", default=[DEFAULT_WORD_LIST],
        help="plain word lists, one word per line, to fill in what n-grams miss",
    )
    args = parser.parse_args()

    extra = [path for path in args.extra_words if path.exists()]
    missing = [str(path) for path in args.extra_words if not path.exists()]
    if missing:
        print(f"Skipping missing word list(s): {', '.join(missing)}")

    counts = harvest(args.arpa.resolve(), args.min_order)
    words, added, size = write_asset(counts, extra, args.output.resolve())
    digest = hashlib.sha256(args.output.resolve().read_bytes()).hexdigest()
    print(
        f"Harvested {len(counts)} distinct spellings from the corpus, "
        f"added {added} from word lists, kept {words} words\n"
        f"Wrote {args.output} ({size} bytes, sha256={digest})"
    )


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Replace a MedASR ONNX model's logits output with per-frame top-k alternatives.

Greedy CTC spells words one frame at a time out of a 512-piece vocabulary, so a
single wrong frame produces a non-word ("beely" for "belly"). Repairing those on
the phone needs the runners-up, but copying all 512 logits per frame to Java is
wasteful. The graph therefore ends in LogSoftmax + TopK: comparable scores for
the k best pieces per frame, which is all the word repair ever looks at.

Like add_medasr_argmax.py before it, this only needs onnx and onnxruntime, so an
already-exported model can be upgraded without the PyTorch checkpoint.
"""

from __future__ import annotations

import argparse
import hashlib
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper
import onnxruntime as ort

# Eight covers the alternatives a repair realistically walks: measured on the
# checkpoint's own test audio, the true piece is inside the top 8 essentially
# whenever it is inside the top 32.
TOP_K = 8


def replace_logits_with_top_k(model: onnx.ModelProto, k: int) -> None:
    graph = model.graph
    if len(graph.output) != 1:
        raise ValueError(f"Expected one output, found {len(graph.output)}")
    logits_name = graph.output[0].name

    graph.initializer.append(
        helper.make_tensor("ctc_top_k", TensorProto.INT64, [1], [k])
    )
    graph.node.append(
        helper.make_node(
            "LogSoftmax",
            inputs=[logits_name],
            outputs=["log_probs"],
            axis=-1,
            name="ctc_log_probs",
        )
    )
    graph.node.append(
        helper.make_node(
            "TopK",
            inputs=["log_probs", "ctc_top_k"],
            outputs=["topk_logprobs", "topk_ids"],
            axis=-1,
            largest=1,
            sorted=1,
            name="ctc_topk",
        )
    )
    del graph.output[:]
    graph.output.append(
        helper.make_tensor_value_info(
            "topk_logprobs", TensorProto.FLOAT, ["batch", "logit_frames", k]
        )
    )
    graph.output.append(
        helper.make_tensor_value_info(
            "topk_ids", TensorProto.INT64, ["batch", "logit_frames", k]
        )
    )
    onnx.checker.check_model(model)


def verify_tail(k: int, vocabulary: int = 512, frames: int = 97) -> None:
    """Run the appended nodes alone against NumPy.

    The quantized body is not touched by this script, and desktop onnxruntime
    cannot execute its ConvInteger kernels anyway, so correctness here is
    entirely a question of what LogSoftmax + TopK do to a frame of logits.
    """
    graph = helper.make_graph(
        nodes=[],
        name="ctc_tail",
        inputs=[
            helper.make_tensor_value_info(
                "logits", TensorProto.FLOAT, [1, frames, vocabulary]
            )
        ],
        outputs=[helper.make_tensor_value_info("logits", TensorProto.FLOAT, None)],
    )
    tail = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 18)])
    # onnx writes a newer IR than the installed runtime loads; the exported
    # model keeps whatever IR version it already had.
    tail.ir_version = 10
    replace_logits_with_top_k(tail, k)

    rng = np.random.default_rng(20260919)
    logits = rng.normal(0.0, 4.0, size=(1, frames, vocabulary)).astype(np.float32)
    shifted = logits - logits.max(axis=-1, keepdims=True)
    expected_log_probs = shifted - np.log(np.exp(shifted).sum(axis=-1, keepdims=True))
    expected_ids = np.argmax(logits, axis=-1).astype(np.int64)

    session = ort.InferenceSession(
        tail.SerializeToString(), providers=["CPUExecutionProvider"]
    )
    log_probs, ids = session.run(["topk_logprobs", "topk_ids"], {"logits": logits})

    # The best of k has to stay exactly what greedy decoding used to emit, or
    # the repair would be correcting a different transcript than it reports.
    np.testing.assert_array_equal(ids[..., 0], expected_ids)
    np.testing.assert_allclose(
        log_probs, np.take_along_axis(expected_log_probs, ids, axis=-1), atol=1e-5
    )
    assert np.all(np.diff(log_probs, axis=-1) <= 1e-6), "TopK must return sorted scores"
    print(f"Verified LogSoftmax + TopK({k}) against NumPy on {frames} frames")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path, help="model whose only output is logits")
    parser.add_argument("output", type=Path)
    parser.add_argument("--k", type=int, default=TOP_K)
    args = parser.parse_args()

    verify_tail(args.k)

    source = args.input.resolve()
    destination = args.output.resolve()
    model = onnx.load(source)
    replace_logits_with_top_k(model, args.k)
    onnx.save(model, destination)

    digest = hashlib.sha256(destination.read_bytes()).hexdigest()
    print(f"Wrote {destination} ({destination.stat().st_size} bytes, sha256={digest})")


if __name__ == "__main__":
    main()

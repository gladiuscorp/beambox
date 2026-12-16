#!/usr/bin/env python3
"""Add an ArgMax output to an existing MedASR ONNX model and verify it.

This lightweight migration only needs onnx and onnxruntime; it avoids loading
the original PyTorch checkpoint when upgrading an already-exported model.
"""

from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper
import onnxruntime as ort


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()

    source = args.input.resolve()
    destination = args.output.resolve()
    model = onnx.load(source)
    graph = model.graph
    if len(graph.output) != 1:
        raise ValueError(f"Expected one output, found {len(graph.output)}")
    logits_name = graph.output[0].name

    # Validate against a deterministic, short feature tensor before replacing
    # the public graph output. The model's feature time axis is dynamic.
    rng = np.random.default_rng(20260901)
    features = rng.normal(-2.0, 1.0, size=(1, 98, 128)).astype(np.float32)
    mask = np.ones((1, 98), dtype=np.bool_)
    before = ort.InferenceSession(str(source), providers=["CPUExecutionProvider"])
    logits = before.run(
        [logits_name],
        {"input_features": features, "attention_mask": mask},
    )[0]
    expected = np.argmax(logits, axis=-1).astype(np.int64)

    graph.node.append(
        helper.make_node(
            "ArgMax",
            inputs=[logits_name],
            outputs=["token_ids"],
            axis=-1,
            keepdims=0,
            select_last_index=0,
            name="ctc_token_ids",
        )
    )
    del graph.output[:]
    graph.output.append(
        helper.make_tensor_value_info(
            "token_ids", TensorProto.INT64, ["batch", "logit_frames"]
        )
    )
    onnx.checker.check_model(model)
    onnx.save(model, destination)

    after = ort.InferenceSession(str(destination), providers=["CPUExecutionProvider"])
    actual = after.run(
        ["token_ids"],
        {"input_features": features, "attention_mask": mask},
    )[0]
    np.testing.assert_array_equal(actual, expected)
    print(
        f"Verified exact token equivalence: {source.name} -> {destination.name} "
        f"({actual.shape[1]} frames)"
    )


if __name__ == "__main__":
    main()

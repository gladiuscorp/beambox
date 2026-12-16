#!/usr/bin/env python3
"""Export a locally downloaded google/medasr checkpoint for Eeboard Android.

The checkpoint is gated. Authenticate and download it with the Hugging Face CLI;
never pass or embed a token in this script or in the Android application.
"""

from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from transformers import AutoModelForCTC, AutoProcessor

sys.path.insert(0, str(Path(__file__).resolve().parent))
from add_medasr_topk import TOP_K, replace_logits_with_top_k, verify_tail  # noqa: E402


class LogitsOnly(torch.nn.Module):
    def __init__(self, model: torch.nn.Module) -> None:
        super().__init__()
        self.model = model

    def forward(self, input_features: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
        return self.model(input_features=input_features, attention_mask=attention_mask).logits


def find_sensitive_nodes(model: onnx.ModelProto) -> list[str]:
    """Keep input subsampling and the final CTC head in FP32 for cleaner logits.

    Dynamic INT8 quantization on the acoustic input convolutions and the final
    512-class projection hurts rare and quiet words while saving <1 MB.
    """
    producer = {out: node for node in model.graph.node for out in node.output}
    exclude: set[str] = set()

    # Walk backward from the logits output to the final linear/conv projection.
    queue = [out.name for out in model.graph.output]
    visited: set[str] = set()
    while queue:
        name = queue.pop(0)
        if name in visited:
            continue
        visited.add(name)
        node = producer.get(name)
        if node is None:
            continue
        if node.op_type in {"MatMul", "Gemm", "Conv"}:
            if node.name:
                exclude.add(node.name)
            continue
        queue.extend(node.input)

    # Also keep the first two input subsampling Conv layers and all Conformer
    # depthwise Conv layers (group > 1) in FP32: depthwise convs have tiny
    # parameter counts and quantizing them degrades acoustic detail.
    conv_count = 0
    for node in model.graph.node:
        if node.op_type == "Conv":
            group = 1
            for attr in node.attribute:
                if attr.name == "group":
                    group = attr.i
                    break
            if conv_count < 2 or group > 1:
                if node.name:
                    exclude.add(node.name)
            conv_count += 1

    return sorted(exclude)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("model_dir", type=Path, nargs="?", default=Path("models/google-medasr"))
    args = parser.parse_args()
    model_dir = args.model_dir.resolve()
    fp32 = model_dir / "medasr-fp32.onnx"
    int8 = model_dir / "medasr-int8-topk.onnx"

    processor = AutoProcessor.from_pretrained(model_dir, local_files_only=True)
    model = AutoModelForCTC.from_pretrained(model_dir, local_files_only=True).eval()
    # Shape tracing only; the time axes are exported dynamically below.
    audio = np.zeros(16_000, dtype=np.float32)
    inputs = processor(audio, sampling_rate=16_000, return_tensors="pt")

    torch.onnx.export(
        LogitsOnly(model).eval(),
        (inputs["input_features"], inputs["attention_mask"]),
        str(fp32),
        input_names=["input_features", "attention_mask"],
        output_names=["logits"],
        dynamic_axes={
            "input_features": {0: "batch", 1: "feature_frames"},
            "attention_mask": {0: "batch", 1: "feature_frames"},
            "logits": {0: "batch", 1: "logit_frames"},
        },
        opset_version=18,
        do_constant_folding=True,
        dynamo=False,
    )
    onnx.checker.check_model(str(fp32))
    sensitive_nodes = find_sensitive_nodes(onnx.load(str(fp32)))
    print(f"Excluding {len(sensitive_nodes)} sensitive nodes from INT8 quantization: {sensitive_nodes}")
    quantize_dynamic(
        model_input=str(fp32),
        model_output=str(int8),
        per_channel=True,
        weight_type=QuantType.QInt8,
        nodes_to_exclude=sensitive_nodes,
        extra_options={"MatMulConstBOnly": True},
    )
    onnx.checker.check_model(str(int8))

    # Prove dynamic inference works before deleting the much larger
    # intermediate. The float graph is what runs here: desktop onnxruntime has
    # no kernel for the quantized model's ConvInteger, though Android does.
    features = processor(audio, sampling_rate=16_000, return_tensors="np")
    logits = ort.InferenceSession(
        str(fp32), providers=["CPUExecutionProvider"]
    ).run(
        ["logits"],
        {
            "input_features": features["input_features"],
            "attention_mask": features["attention_mask"].astype(np.bool_),
        },
    )[0]
    assert logits.shape[0] == 1 and logits.shape[2] == 512

    # The phone repairs non-words out of the runner-up pieces per frame, so the
    # graph ends in LogSoftmax + TopK rather than a bare ArgMax.
    verify_tail(TOP_K, vocabulary=logits.shape[2])
    quantized = onnx.load(int8)
    replace_logits_with_top_k(quantized, TOP_K)
    onnx.save(quantized, int8)

    digest = hashlib.sha256(int8.read_bytes()).hexdigest()
    print(f"Wrote {int8} ({int8.stat().st_size} bytes, sha256={digest})")
    fp32.unlink()


if __name__ == "__main__":
    main()

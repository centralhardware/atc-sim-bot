#!/usr/bin/env python3
"""Turn the trained NLU model (server/src/main/resources/nlu/model.onnx, written by ml/train.py) into nlu/weights.json:
the same float32 tensors as base64, for the plain-Kotlin forward pass in shared/.../NluModel.kt (it runs in the browser).
Run after every retrain; NluParityTest fails while weights.json is stale."""
import base64, json, sys
import numpy as np, onnx
from onnx import numpy_helper

src = sys.argv[1] if len(sys.argv) > 1 else "server/src/main/resources/nlu/model.onnx"
dst = sys.argv[2] if len(sys.argv) > 2 else "server/src/main/resources/nlu/weights.json"
m = onnx.load(src)
init = {i.name: numpy_helper.to_array(i) for i in m.graph.initializer}
nodes = m.graph.node
gru = [n for n in nodes if n.op_type == "GRU"]
assert len(gru) == 2 and all(any(a.name == "linear_before_reset" and a.i == 1 for a in g.attribute) for g in gru)
tag_w = next(init[i] for n in nodes if n.op_type == "MatMul" for i in n.input if i in init)  # [2h, tags]
out = {"emb": init["emb.weight"]}
for k in range(3):
    out[f"conv{k}.w"] = init[f"convs.{k}.weight"]; out[f"conv{k}.b"] = init[f"convs.{k}.bias"]
out["proj.w"] = init["proj.weight"]; out["proj.b"] = init["proj.bias"]
for l, g in enumerate(gru):  # ONNX GRU: W [dir, 3h (z r n), in], R [dir, 3h, h], B [dir, 6h] = Wb ++ Rb
    out[f"gru{l}.W"] = init[g.input[1]]; out[f"gru{l}.R"] = init[g.input[2]]; out[f"gru{l}.B"] = init[g.input[3]]
out["tag.w"] = tag_w; out["tag.b"] = init["tag.bias"]
out["intent.w"] = init["intent.weight"]; out["intent.b"] = init["intent.bias"]
doc = {k: {"shape": list(v.shape), "data": base64.b64encode(np.ascontiguousarray(v, dtype="<f4").tobytes()).decode()} for k, v in out.items()}
with open(dst, "w") as f:
    json.dump(doc, f, separators=(",", ":"))
print(dst, sum(v.size for v in out.values()), "floats")

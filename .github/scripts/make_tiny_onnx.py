"""Tiny Conv+Add model used to check whether the NPU is reachable at all."""
import sys
import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto

x = helper.make_tensor_value_info("x", TensorProto.FLOAT, [1, 8, 64, 64])
y = helper.make_tensor_value_info("y", TensorProto.FLOAT, [1, 8, 64, 64])
w = numpy_helper.from_array((np.random.RandomState(0).randn(8, 8, 3, 3) * 0.1).astype(np.float32), "w")
graph = helper.make_graph(
    [helper.make_node("Conv", ["x", "w"], ["c"], pads=[1, 1, 1, 1]),
     helper.make_node("Add", ["c", "x"], ["y"])],
    "tiny", [x], [y], [w])
model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
model.ir_version = 8
onnx.checker.check_model(model)
onnx.save(model, sys.argv[1])
print("wrote", sys.argv[1])

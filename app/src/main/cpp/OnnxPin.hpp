// Turns a scalar graph input of an ONNX model into a constant, in memory, without a protobuf
// library: Zoom Enhance's graph blends two weight sets by a "denoise" input on every run, and
// as long as that is an input the convolution weights are computed tensors, which the
// hardware execution providers (NNAPI) and the CPU's weight prepacking do not take. With the
// value fixed, ONNX Runtime folds the blend into plain constant weights when it loads the copy.
//
// Pure C++ (no JNI/Android/ONNX Runtime headers) so the desktop harness can test it.
#pragma once

#include <cstddef>
#include <string>

namespace onnxpin {

// A copy of the serialized ModelProto [data] in which the graph input [name] is removed and
// an initializer of the same name (float32, shape [1], [value]) is added. Empty when the bytes
// are not a model this can parse or [name] is not a graph input.
std::string pinScalarInput(const char* data, size_t size, const std::string& name, float value);

}  // namespace onnxpin

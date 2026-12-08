// Turns a scalar graph input of an ONNX model into a constant, in memory. See OnnxPin.hpp.

#include "OnnxPin.hpp"

#include <cstdint>
#include <cstring>

namespace onnxpin {
namespace {

// Protocol buffer wire types.
constexpr int kVarint = 0;
constexpr int kFixed64 = 1;
constexpr int kLengthDelimited = 2;
constexpr int kFixed32 = 5;

// Field numbers (onnx.proto3).
constexpr uint32_t kModelGraph = 7;         // ModelProto.graph
constexpr uint32_t kGraphInitializer = 5;   // GraphProto.initializer
constexpr uint32_t kGraphInput = 11;        // GraphProto.input
constexpr uint32_t kValueInfoName = 1;      // ValueInfoProto.name
constexpr uint32_t kTensorDims = 1;         // TensorProto.dims
constexpr uint32_t kTensorDataType = 2;     // TensorProto.data_type
constexpr uint32_t kTensorName = 8;         // TensorProto.name
constexpr uint32_t kTensorRawData = 9;      // TensorProto.raw_data
constexpr uint64_t kFloat = 1;              // TensorProto.DataType.FLOAT

struct Reader {
    const uint8_t* p;
    const uint8_t* end;

    bool varint(uint64_t& value) {
        value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (p >= end) return false;
            const uint8_t byte = *p++;
            value |= static_cast<uint64_t>(byte & 0x7f) << shift;
            if (!(byte & 0x80)) return true;
        }
        return false;
    }
};

// One field: its tag, and for length-delimited fields the payload. [whole] spans the field
// including its tag, so it can be copied unchanged.
struct Field {
    uint32_t number = 0;
    int wireType = 0;
    const uint8_t* payload = nullptr;
    size_t payloadSize = 0;
    const uint8_t* whole = nullptr;
    size_t wholeSize = 0;
};

bool next(Reader& r, Field& f) {
    f.whole = r.p;
    uint64_t tag = 0;
    if (!r.varint(tag)) return false;
    f.number = static_cast<uint32_t>(tag >> 3);
    f.wireType = static_cast<int>(tag & 7);
    f.payload = nullptr;
    f.payloadSize = 0;
    switch (f.wireType) {
        case kVarint: {
            uint64_t ignored = 0;
            if (!r.varint(ignored)) return false;
            break;
        }
        case kFixed64:
            if (r.end - r.p < 8) return false;
            r.p += 8;
            break;
        case kFixed32:
            if (r.end - r.p < 4) return false;
            r.p += 4;
            break;
        case kLengthDelimited: {
            uint64_t length = 0;
            if (!r.varint(length) || length > static_cast<uint64_t>(r.end - r.p)) return false;
            f.payload = r.p;
            f.payloadSize = static_cast<size_t>(length);
            r.p += length;
            break;
        }
        default:
            return false;  // groups (3, 4) do not occur in ONNX files
    }
    f.wholeSize = static_cast<size_t>(r.p - f.whole);
    return true;
}

void putVarint(std::string& out, uint64_t value) {
    while (value >= 0x80) {
        out.push_back(static_cast<char>((value & 0x7f) | 0x80));
        value >>= 7;
    }
    out.push_back(static_cast<char>(value));
}

void putTag(std::string& out, uint32_t number, int wireType) {
    putVarint(out, (static_cast<uint64_t>(number) << 3) | static_cast<uint64_t>(wireType));
}

void putBytes(std::string& out, uint32_t number, const void* data, size_t size) {
    putTag(out, number, kLengthDelimited);
    putVarint(out, size);
    out.append(static_cast<const char*>(data), size);
}

// The ValueInfoProto's name, or "" when it has none.
std::string valueInfoName(const Field& input) {
    Reader r{input.payload, input.payload + input.payloadSize};
    Field f;
    while (r.p < r.end) {
        if (!next(r, f)) return {};
        if (f.number == kValueInfoName && f.wireType == kLengthDelimited) {
            return std::string(reinterpret_cast<const char*>(f.payload), f.payloadSize);
        }
    }
    return {};
}

// A float32 TensorProto of shape [1] holding [value] (little-endian raw_data, as ONNX specifies).
std::string scalarTensor(const std::string& name, float value) {
    std::string t;
    putTag(t, kTensorDims, kVarint);
    putVarint(t, 1);
    putTag(t, kTensorDataType, kVarint);
    putVarint(t, kFloat);
    putBytes(t, kTensorName, name.data(), name.size());
    uint8_t raw[4];
    uint32_t bits = 0;
    std::memcpy(&bits, &value, 4);
    for (int i = 0; i < 4; ++i) raw[i] = static_cast<uint8_t>(bits >> (8 * i));
    putBytes(t, kTensorRawData, raw, 4);
    return t;
}

// The GraphProto without the input [name], with the constant appended; "" if [name] is not an input.
std::string pinGraph(const Field& graph, const std::string& name, float value) {
    std::string out;
    out.reserve(graph.payloadSize + 64);
    Reader r{graph.payload, graph.payload + graph.payloadSize};
    Field f;
    bool found = false;
    while (r.p < r.end) {
        if (!next(r, f)) return {};
        if (f.number == kGraphInput && f.wireType == kLengthDelimited && valueInfoName(f) == name) {
            found = true;  // dropped: it becomes an initializer below
            continue;
        }
        out.append(reinterpret_cast<const char*>(f.whole), f.wholeSize);
    }
    if (!found) return {};
    const std::string tensor = scalarTensor(name, value);
    putBytes(out, kGraphInitializer, tensor.data(), tensor.size());
    return out;
}

}  // namespace

std::string pinScalarInput(const char* data, size_t size, const std::string& name, float value) {
    if (!data || size == 0 || name.empty()) return {};
    const auto* begin = reinterpret_cast<const uint8_t*>(data);
    Reader r{begin, begin + size};
    std::string out;
    out.reserve(size + 64);
    Field f;
    bool pinned = false;
    while (r.p < r.end) {
        if (!next(r, f)) return {};
        if (f.number == kModelGraph && f.wireType == kLengthDelimited && !pinned) {
            const std::string graph = pinGraph(f, name, value);
            if (graph.empty()) return {};
            putBytes(out, kModelGraph, graph.data(), graph.size());
            pinned = true;
            continue;
        }
        out.append(reinterpret_cast<const char*>(f.whole), f.wholeSize);
    }
    return pinned ? out : std::string();
}

}  // namespace onnxpin

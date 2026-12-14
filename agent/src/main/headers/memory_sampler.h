#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>
#include "memory_sample.h"

namespace instructive {
class Sampler;

// All calls are serialized by RecordingSession. No perf work on the SIGPROF path.
class MemorySampler {
    struct State;
    std::unique_ptr<State> state_;
public:
    MemorySampler();
    ~MemorySampler();
    std::string start(int period, int operations, int latency, bool raw, bool probe);
    void disable();
    void release();
    size_t drain(Sampler& sampler, MemorySample* data, size_t capacity);
    std::vector<int64_t> touched();
    std::vector<std::string> metadata();
};
}  // namespace instructive

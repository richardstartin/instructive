#pragma once

#include <cstddef>
#include <cstdint>
#if defined(__linux__)
#include <linux/perf_event.h>
#endif

namespace instructive {

// Little endian, fixed-width wire layout shared with MemoryProfile.
struct MemorySample {
    uint64_t time = 0, pc = 0, address = 0, source = 0, weight = 0, code_begin = 0;
    int32_t tid = 0, cpu = -1, compile_id = -1;
    uint32_t flags = 0, data_map = 0, code_map = 0;
    enum : uint32_t { EXACT = 1, ADDRESS = 2, SPE = 4, RAW = 8, STORE = 16, LOAD = 32, FILE_OFFSET = 64 };

    bool matches(int operations) const {
        return ((operations & 1) && (flags & LOAD)) || ((operations & 2) && (flags & STORE));
    }
};
static_assert(sizeof(MemorySample) == 72 && offsetof(MemorySample, flags) == 60);

#if defined(__linux__)
// PERF_RECORD_SAMPLE in the field order requested by MemoryPmu for IBS and PEBS.
bool decode_memory_sample(const perf_event_header& header, const uint64_t (&fields)[7], MemorySample& sample);

// An AUX descriptor covers [offset, end). A collision can accompany valid packets.
struct SpeRange {
    uint64_t end;
    bool readable;
    bool truncated;
    bool collision;

    SpeRange(uint64_t offset, uint64_t length, uint64_t flags, uint64_t head, uint64_t tail, size_t capacity);
};
#endif

// Decode SPE packets across AUX descriptors, including packets straddling a ring wrap.
// Only the load/store class and EL0 instruction addresses can produce a sample.
class SpeDecoder {
    MemorySample current_;
    uint64_t payload_ = 0;
    unsigned remaining_ = 0;
    uint8_t header_ = 0, extension_ = 0;
    bool extended_ = false, skip_ = false;

public:
    void reset() { *this = SpeDecoder(); }

    bool feed(uint8_t byte, MemorySample& out) {
        if (remaining_ == 0) {
            if (!extended_ && (byte & 0xfc) == 0x20) {
                extended_ = true;
                extension_ = byte & 3;
                return false;
            }
            skip_ = extended_ && extension_ != 0;
            extended_ = false;
            if (byte == 0) return false;
            if (byte == 1) { // END without a timestamp cannot be joined to a compilation
                current_ = {};
                return false;
            }
            header_ = byte;
            remaining_ = 1u << ((byte >> 4) & 3);
            payload_ = 0;
            return false;
        }
        unsigned width = 1u << ((header_ >> 4) & 3);
        payload_ |= uint64_t(byte) << (8 * (width - remaining_));
        if (--remaining_ || skip_) return false;
        constexpr uint64_t address = (uint64_t{1} << 56) - 1;
        if (header_ == 0xb0) {
            current_.pc = ((payload_ >> 61) & 3) == 0 ? payload_ & address : 0;
        } else if (header_ == 0xb2) {
            current_.address = payload_ & address;
        } else if (header_ == 0x49) {
            current_.flags = MemorySample::SPE | MemorySample::EXACT |
                    ((payload_ & 1) ? MemorySample::STORE : MemorySample::LOAD);
        } else if ((header_ & 0xcf) == 0x42) {
            current_.source |= payload_ & 0xffffffff;
        } else if ((header_ & 0xcf) == 0x43) {
            current_.source |= (payload_ & 0xffff) << 32 | (uint64_t{1} << 63);
        } else if (header_ >= 0x98 && header_ <= 0x9a) {
            current_.weight |= payload_ << (header_ == 0x98 ? 0 : (header_ == 0x99 ? 32 : 48));
        } else if (header_ == 0x71) {
            out = current_;
            current_ = {};
            out.time = payload_;
            return out.pc && out.time && out.flags;
        }
        return false;
    }
};

}  // namespace instructive

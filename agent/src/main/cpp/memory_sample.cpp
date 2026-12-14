#include "memory_sample.h"

#if defined(__linux__)
namespace instructive {

bool decode_memory_sample(const perf_event_header& header, const uint64_t (&fields)[7], MemorySample& sample) {
    if (header.size != sizeof(header) + sizeof(fields)
            || (header.misc & PERF_RECORD_MISC_CPUMODE_MASK) != PERF_RECORD_MISC_USER) {
        return false;
    }
    sample = {};
    sample.pc = fields[0];
    sample.tid = static_cast<int32_t>(fields[1] >> 32); // pid then tid, little endian
    sample.time = fields[2];
    sample.address = fields[3];
    sample.cpu = static_cast<int32_t>(fields[4]);
    sample.weight = fields[5];
    sample.source = fields[6];
    if (header.misc & PERF_RECORD_MISC_EXACT_IP) {
        sample.flags |= MemorySample::EXACT;
    }
    if (sample.source & PERF_MEM_OP_LOAD) {
        sample.flags |= MemorySample::LOAD;
    }
    if (sample.source & PERF_MEM_OP_STORE) {
        sample.flags |= MemorySample::STORE;
    }
    return true;
}

SpeRange::SpeRange(uint64_t offset, uint64_t length, uint64_t flags, uint64_t head, uint64_t tail, size_t capacity)
    : end(offset + length),
      readable(offset == tail && head - offset <= capacity && length <= head - offset &&
               !(flags & ~(PERF_AUX_FLAG_COLLISION | PERF_AUX_FLAG_TRUNCATED))),
      truncated(flags & PERF_AUX_FLAG_TRUNCATED),
      collision(flags & PERF_AUX_FLAG_COLLISION) {
    // Don't release bytes the kernel hasn't published or move the tail backwards.
    if (end - tail > head - tail) {
        end = offset - tail > head - tail ? tail : head;
    }
}

}  // namespace instructive
#endif

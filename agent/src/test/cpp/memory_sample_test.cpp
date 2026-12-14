#include "memory_sample.h"
#include "memory_events.h"
#include "memory_maps.h"
#include <sstream>
#include <cassert>
#include <cstdint>

using namespace instructive;

#if defined(__linux__)
static void memory_maps() {
    MemoryMaps maps;
    std::istringstream first("3000-4000 r-xp 0 00:01 1 /one.so\n");
    maps.refresh(first);
    assert(maps.find(0x3000)->id == 1 && !maps.find(0x4000));

    std::istringstream more("1000-2000 r-xp 0 00:01 2 /two.so\n3000-4000 r-xp 0 00:01 1 /one.so\n");
    maps.refresh(more);
    assert(!maps.failed && maps.find(0x1000)->id == 2 && maps.find(0x3100)->id == 1);

    std::istringstream failed;
    failed.setstate(std::ios::badbit);
    maps.refresh(failed);
    assert(maps.failed && maps.find(0x3100)->name == "/one.so" && maps.last_id == 2);

    std::istringstream replaced("3000-4000 r-xp 0 00:01 3 /three.so\n");
    maps.refresh(replaced);
    assert(!maps.find(0x1000) && maps.find(0x3000)->id == 3);
}

static void memory_limits() {
    MemoryEvent load, store, spe;
    load.auxiliary.size = sizeof(perf_event_attr);
    spe.spe = true;
    MemoryLimits intel({load, store}, 4096);
    assert(intel.threads == 455 && intel.descriptors == 3);
    assert(MemoryLimits({store}, 4096).threads == 512);
    assert(MemoryLimits({spe}, 4096).threads == 327);
    assert(MemoryLimits({spe}, 65536).threads == 20);
    assert(MemoryLimits::available(128, 93) == intel.descriptors);
    assert(MemoryLimits::available(128, 96) == 0);
    assert(MemoryLimits::available(16, 5) == 0);
    assert(MemoryLimits::available(128, 8) == 30);
    assert(MemoryLimits::available(128, 38, 30) == 0);
    assert(MemoryLimits::available(128, 37, 29) == 1);
    assert(MemoryLimits::available(128, 90, 30) == 0);
}

static void perf_sample() {
    perf_event_header header{PERF_RECORD_SAMPLE, PERF_RECORD_MISC_USER | PERF_RECORD_MISC_EXACT_IP, 64};
    uint64_t fields[] = {0x400020, uint64_t{23} << 32 | 7, 42, 0x1234, 3,
                         0xabcd123400000190ULL, PERF_MEM_OP_LOAD};
    MemorySample s;
    assert(decode_memory_sample(header, fields, s));
    assert(s.pc == 0x400020 && s.tid == 23 && s.time == 42 && s.cpu == 3);
    assert(s.address == 0x1234 && s.weight == fields[5] && s.source == fields[6]);
    assert(s.flags == (MemorySample::LOAD | MemorySample::EXACT));

    header.misc = PERF_RECORD_MISC_USER;
    fields[6] = PERF_MEM_OP_STORE;
    assert(decode_memory_sample(header, fields, s));
    assert(s.flags == MemorySample::STORE);
    assert(!s.matches(1) && s.matches(2) && s.matches(3));
    fields[6] = PERF_MEM_OP_NA;
    assert(decode_memory_sample(header, fields, s));
    assert(!s.matches(3));
    header.size -= 8;
    assert(!decode_memory_sample(header, fields, s));
    header.size = 64;
    header.misc = PERF_RECORD_MISC_KERNEL;
    assert(!decode_memory_sample(header, fields, s));
}

static void aux_descriptors() {
    // A logical range can wrap in the ring and still be readable.
    SpeRange wrapped(60, 12, PERF_AUX_FLAG_COLLISION, 72, 60, 64);
    assert(wrapped.readable && wrapped.collision && wrapped.end == 72);
    SpeRange full(72, 0, PERF_AUX_FLAG_TRUNCATED, 72, 72, 64);
    assert(full.truncated && full.end == 72);
    SpeRange partial(72, 16, PERF_AUX_FLAG_TRUNCATED | PERF_AUX_FLAG_PARTIAL, 88, 72, 64);
    assert(partial.truncated && !partial.readable && partial.end == 88);
    assert(!SpeRange(72, 16, 0, 88, 60, 64).readable);
    assert(!SpeRange(72, 16, 0, 144, 72, 64).readable);
    SpeRange stale(48, 8, 0, 88, 72, 64);
    assert(!stale.readable && stale.end == 72);
    SpeRange beyond(72, 24, 0, 88, 72, 64);
    assert(!beyond.readable && beyond.end == 88);
}
#endif

int main() {
#if defined(__linux__)
    memory_limits();
    memory_maps();
    perf_sample();
    aux_descriptors();
#endif
    SpeDecoder decoder;
    MemorySample sample;
    auto packet = [&](uint8_t header, uint64_t value) {
        assert(!decoder.feed(header, sample));
        unsigned width = 1u << ((header >> 4) & 3);
        bool ready = false;
        for (unsigned i = 0; i < width; ++i) {
            assert(!ready);
            ready = decoder.feed(uint8_t(value >> (i * 8)), sample);
        }
        return ready;
    };
    assert(!packet(0xb0, 0x8000000000400020ULL));
    assert(!packet(0xb2, 0xff00000012345678ULL));
    assert(!packet(0x49, 0));
    assert(!packet(0x52, 0x308));
    assert(!packet(0x43, 7));
    assert(!packet(0x98, 777));
    assert(!packet(0x99, 123));
    assert(packet(0x71, 0x123456789ULL));
    assert(sample.pc == 0x400020 && sample.address == 0x12345678);
    assert(sample.time == 0x123456789ULL && sample.weight == (uint64_t{123} << 32 | 777));
    assert(sample.source == 0x8000000700000308ULL);
    assert(sample.flags == (MemorySample::LOAD | MemorySample::EXACT | MemorySample::SPE));
    // Reject kernel IPs and incomplete records, and avoid carrying stale fields over.
    packet(0xb0, 0xa000000000400020ULL);
    packet(0x49, 1);
    assert(!packet(0x71, 1));
    packet(0xb0, 123);
    decoder.reset();
    packet(0x49, 1);
    assert(!packet(0x71, 2));
    packet(0xb0, 456);
    packet(0x49, 1);
    assert(packet(0x71, 3));
    assert(sample.pc == 456 && sample.address == 0 && sample.weight == 0);
    assert(sample.flags & MemorySample::STORE);
}

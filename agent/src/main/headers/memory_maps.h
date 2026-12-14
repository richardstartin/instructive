#pragma once

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <istream>
#include <string>
#include <utility>
#include <vector>

namespace instructive {

struct Mapping {
    uint64_t begin, end, offset;
    std::string name;
    uint32_t id;
};

struct MemoryMaps {
    std::vector<Mapping> ranges;
    uint32_t last_id = 0;
    bool truncated = false, failed = false;

    // Keep IDs stable across a library load. A replaced range gets a new ID
    // so old samples can never inherit a different file's name.
    void refresh(std::istream& in) {
        constexpr size_t limit = 16384;
        uint32_t next = last_id;
        std::vector<Mapping> current;
        std::string line;
        size_t scanned = 0;
        while (std::getline(in, line)) {
            if (++scanned > limit) {
                truncated = true;
                break;
            }
            unsigned long long begin, end, offset;
            int pos = 0;
            if (std::sscanf(line.c_str(), "%llx-%llx %*s %llx %*s %*s %n", &begin, &end, &offset, &pos) != 3 || !pos)
                continue;
            std::string label = line.substr(pos, 512);
            if (label.empty()) label = "[anonymous]";
            // File paths may contain arbitrary non-UTF8 bytes.
            for (char& ch : label) if (ch < 32 || ch > 126) ch = '?';
            auto old = find(begin);
            uint32_t id;
            if (old && old->begin == begin && old->end == end && old->offset == offset && old->name == label) {
                id = old->id;
            } else if (next < limit) {
                id = ++next;
            } else {
                truncated = true;
                continue;
            }
            current.push_back({begin, end, offset, std::move(label), id});
        }
        // A failed /proc read must not invalidate previously recorded IDs.
        if (in.bad() || (in.fail() && !in.eof()) || current.empty()) {
            failed = true;
            return;
        }
        last_id = next;
        ranges.swap(current);
    }

    const Mapping* find(uint64_t address) const {
        auto after = std::upper_bound(ranges.begin(), ranges.end(), address,
                [](uint64_t addr, const Mapping& m) { return addr < m.begin; });
        if (after == ranges.begin() || address >= (after - 1)->end) return nullptr;
        return &*(after - 1);
    }
};
}  // namespace instructive

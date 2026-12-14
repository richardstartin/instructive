#pragma once
#if defined(__linux__)
#include <algorithm>
#include <linux/perf_event.h>
#include <dirent.h>
#include <fstream>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace instructive {
struct MemoryEvent {
    perf_event_attr attr{};
    std::string name;
    bool spe = false;
    perf_event_attr auxiliary{};
};

// All threads use the same event group. Budget the whole group before opening
// its first event, including the unsampled leader on some Intel CPUs.
struct MemoryLimits {
    static constexpr size_t data_pages = 8;
    static constexpr size_t aux_pages = 16;
    size_t descriptors = 0;
    size_t threads;

    MemoryLimits(const std::vector<MemoryEvent>& events, size_t page) {
        size_t pages = 0;
        for (const auto& event : events) {
            pages += 1 + data_pages + (event.spe ? aux_pages : 0);
            descriptors += event.auxiliary.size ? 2 : 1;
        }
        threads = pages ? std::min<size_t>(512, (32u << 20) / (pages * page)) : 0;
    }

    // Limit all perf groups together to a quarter of the application's spare
    // descriptors. Repeated refreshes must count groups we already own.
    static size_t available(size_t limit, size_t open, size_t owned = 0) {
        constexpr size_t reserve = 32;
        if (open >= limit || limit - open <= reserve) return 0;
        size_t free = limit - open;
        size_t budget = (free + owned) / 4;
        return budget > owned ? std::min(free - reserve, budget - owned) : 0;
    }
};

// Resolve PMU aliases through the running kernel's sysfs ABI. Never assume a
// raw event number for a different CPU model.
class MemoryPmu {
    std::string path_;
    std::string read(const std::string& file) const {
        std::ifstream in(path_ + file);
        std::string value;
        std::getline(in, value);
        return value;
    }
    void term(perf_event_attr& attr, const std::string& key, uint64_t value) const {
        std::string format = read("format/" + key);
        auto colon = format.find(':');
        std::string word = format.substr(0, colon);
        if (colon == std::string::npos || (word != "config" && word != "config1" && word != "config2"))
            throw std::runtime_error("unsupported PMU field " + key);
        auto& bits = word == "config" ? attr.config : (word == "config1" ? attr.config1 : attr.config2);
        std::istringstream ranges(format.substr(colon + 1));
        std::string range;
        while (std::getline(ranges, range, ',')) {
            auto dash = range.find('-');
            unsigned first = std::stoul(range);
            unsigned last = dash == std::string::npos ? first : std::stoul(range.substr(dash + 1));
            if (last > 63 || first > last) throw std::runtime_error("invalid PMU bit range");
            for (unsigned bit = first; bit <= last; ++bit, value >>= 1)
                bits |= (value & 1) << bit;
        }
        if (value) throw std::runtime_error("PMU value out of range for " + key);
    }
    void alias(perf_event_attr& attr, const std::string& name, int latency) const {
        std::istringstream terms(read("events/" + name));
        std::string part;
        while (std::getline(terms, part, ',')) {
            auto eq = part.find('=');
            auto key = part.substr(0, eq);
            if (key == "ldlat") continue;
            term(attr, key, eq == std::string::npos ? 1 : std::stoull(part.substr(eq + 1), nullptr, 0));
        }
        if (name == "mem-loads") term(attr, "ldlat", latency);
    }

public:
    std::vector<MemoryEvent> discover(int period, int operations, int latency) {
        const std::string root = "/sys/bus/event_source/devices/";
        MemoryEvent event;
        auto& a = event.attr;
        a.size = sizeof(a);
        a.disabled = 1;
        a.exclude_kernel = 1;
        a.exclude_hv = 1;
        a.sample_period = period;
        a.sample_type = PERF_SAMPLE_IP | PERF_SAMPLE_TID | PERF_SAMPLE_TIME | PERF_SAMPLE_ADDR |
                        PERF_SAMPLE_CPU | PERF_SAMPLE_WEIGHT_STRUCT | PERF_SAMPLE_DATA_SRC;
        a.use_clockid = 1;
        a.clockid = CLOCK_MONOTONIC;
        a.read_format = PERF_FORMAT_TOTAL_TIME_ENABLED | PERF_FORMAT_TOTAL_TIME_RUNNING;
        a.wakeup_events = 32;
#if defined(__aarch64__)
        if (latency) throw std::runtime_error("--ldlat is not SPE total latency");
        path_ = root + "arm_spe_0/";
        if (read("type").empty()) throw std::runtime_error("Arm SPE unavailable on this kernel or CPU");
        a.type = std::stoul(read("type"));
        a.sample_type = PERF_SAMPLE_TIME | PERF_SAMPLE_TID | PERF_SAMPLE_CPU;
        a.use_clockid = 0;
        a.clockid = 0;
        a.aux_watermark = 16384;
        term(a, "ts_enable", 1);
        if (operations & 1) term(a, "load_filter", 1);
        if (operations & 2) term(a, "store_filter", 1);
        event.name = "arm_spe_0 (total latency)";
        event.spe = true;
        return {event};
#elif defined(__x86_64__)
        path_ = root + "ibs_op/";
        if (!read("type").empty()) {
            a.type = std::stoul(read("type"));
            event.name = "ibs_op (DC miss latency)";
            if (!read("format/swfilt").empty()) term(a, "swfilt", 1);
            if (latency) {
                if (read("caps/ldlat") != "1" || operations != 1 || latency < 128 || latency > 2048)
                    throw std::runtime_error("IBS --ldlat needs load-only selection and hardware threshold support (128..2048)");
                term(a, "ldlat", latency);
                event.name += " ldlat=" + std::to_string(latency);
            }
            return {event};
        }
        path_ = root + "cpu/";
        if (read("type").empty() || read("events/mem-loads").empty())
            throw std::runtime_error("no supported precise memory PMU (IBS Op or CPU PEBS)");
        a.type = std::stoul(read("type"));
        a.precise_ip = 2;

        std::vector<MemoryEvent> events;
        if (operations & 1) {
            auto load = event;
            if (!read("events/mem-loads-aux").empty()) {
                auto& aux = load.auxiliary;
                aux.size = sizeof(aux);
                aux.type = a.type;
                aux.disabled = 1;
                aux.exclude_kernel = aux.exclude_hv = 1;
                alias(aux, "mem-loads-aux", 0);
                load.attr.disabled = 0; // the auxiliary group leader gates both events
            }
            int threshold = latency ? latency : 30;
            alias(load.attr, "mem-loads", threshold);
            load.name = "cpu/mem-loads/ (use latency) ldlat=" + std::to_string(threshold);
            if (load.auxiliary.size) load.name += " + mem-loads-aux";
            events.push_back(load);
        }
        if (operations & 2) {
            if (read("events/mem-stores").empty())
                throw std::runtime_error("no precise store event, select -t load");
            auto store = event;
            alias(store.attr, "mem-stores", 0);
            store.name = "cpu/mem-stores/";
            events.push_back(store);
        }
        return events;
#else
        throw std::runtime_error("unsupported architecture");
#endif
    }
};
}  // namespace instructive
#endif

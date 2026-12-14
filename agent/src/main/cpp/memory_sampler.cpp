#include "memory_sampler.h"
#include "memory_events.h"
#include "memory_maps.h"
#include "sampler.h"

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <exception>
#include <stdexcept>
#include <unordered_map>
#include <unordered_set>

#if defined(__linux__)
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif

namespace instructive {
#if defined(__linux__)
namespace {
uint64_t now_ns() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return uint64_t(t.tv_sec) * 1000000000 + t.tv_nsec;
}

// Count once per group of new threads. Leave room for the application's own
// opens, even if its soft and hard limits are equal. Concurrent opens can race us.
size_t available_descriptors(size_t owned = 0) {
    rlimit limit{};
    if (getrlimit(RLIMIT_NOFILE, &limit) != 0) {
        throw std::runtime_error("cannot read the file descriptor limit");
    }
    // Newer kernels expose the open count directly on the procfs directory.
    struct stat status{};
    if (stat("/proc/self/fd", &status) == 0 && status.st_size > 0) {
        return MemoryLimits::available(limit.rlim_cur, status.st_size, owned);
    }
    std::unique_ptr<DIR, int(*)(DIR*)> dir(opendir("/proc/self/fd"), closedir);
    if (!dir) throw std::runtime_error("cannot enumerate /proc/self/fd");
    size_t used = 0;
    errno = 0;
    while (auto* entry = readdir(dir.get())) {
        if (entry->d_name[0] != '.') ++used;
    }
    if (errno) throw std::runtime_error("cannot count open file descriptors");
    return MemoryLimits::available(limit.rlim_cur, used, owned);
}

struct Ring {
    int fd = -1, leader = -1;
    pid_t tid;
    size_t page = sysconf(_SC_PAGESIZE);
    size_t size = MemoryLimits::data_pages * page;
    size_t aux_size = MemoryLimits::aux_pages * page;
    perf_event_mmap_page* meta = nullptr;
    uint8_t* aux = nullptr;
    uint64_t next_aux = 0;
    SpeDecoder decoder;

    explicit Ring(pid_t thread) : tid(thread) {}
    ~Ring() {
        if (aux) munmap(aux, aux_size);
        if (meta) munmap(meta, size + page);
        if (fd >= 0) close(fd);
        if (leader >= 0) close(leader);
    }

    int control(unsigned long request) {
        return leader >= 0 ? ioctl(leader, request, PERF_IOC_FLAG_GROUP) : ioctl(fd, request, 0);
    }

    bool open_event(const MemoryEvent& event) {
        const auto& attr = event.attr;
        if (event.auxiliary.size) {
            leader = syscall(SYS_perf_event_open, &event.auxiliary, tid, -1, -1, PERF_FLAG_FD_CLOEXEC);
            if (leader < 0) return false;
        }
        fd = syscall(SYS_perf_event_open, &attr, tid, -1, leader, PERF_FLAG_FD_CLOEXEC);
        if (fd < 0) return false;
        void* area = mmap(nullptr, page + size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (area == MAP_FAILED) return false;
        meta = static_cast<perf_event_mmap_page*>(area);
        if (event.spe) {
            meta->aux_offset = page + size;
            meta->aux_size = aux_size;
            area = mmap(nullptr, aux_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, page + size);
            if (area == MAP_FAILED) return false;
            aux = static_cast<uint8_t*>(area);
        }
        return true;
    }

    void copy(uint64_t at, void* dest, size_t bytes) const {
        auto data = reinterpret_cast<const uint8_t*>(meta) + page;
        at &= size - 1;
        size_t first = std::min(bytes, size - size_t(at));
        std::memcpy(dest, data + at, first);
        if (bytes > first) std::memcpy(static_cast<uint8_t*>(dest) + first, data, bytes - first);
    }
};
}  // namespace

struct MemorySampler::State {
    std::vector<MemoryEvent> events;
    std::unordered_map<int, std::vector<std::unique_ptr<Ring>>> threads;
    std::unordered_map<uint64_t, std::pair<int, uint64_t>> methods;
    MemoryMaps maps;
    uint64_t next_map_refresh = 0, unmapped_code = 0;
    bool maps_dirty = false;
    uint64_t refreshed = 0, lost = 0, dropped = 0, unavailable = 0, throttle = 0;
    uint64_t collisions = 0, truncated = 0;
    uint64_t enabled = 0, running = 0, records = 0, other = 0, filtered = 0, uncertain = 0;
    int operations = 0;
    int first_tid = 0;
    std::exception_ptr drain_failure;
    size_t peak_uncovered = 0;
    bool raw = false, stopped = false;

    void mappings() {
        std::ifstream in("/proc/self/maps");
        maps.refresh(in);
        maps_dirty = false;
    }

    void add(pid_t tid, bool probe, const MemoryLimits& limits, size_t& available) {
        if (available < limits.descriptors) {
            throw std::runtime_error("insufficient file descriptors for memory sampling (check ulimit -n)");
        }
        std::vector<std::unique_ptr<Ring>> group;
        for (auto& event : events) {
            auto ring = std::make_unique<Ring>(tid);
            if (!ring->open_event(event) || (!probe && ring->control(PERF_EVENT_IOC_ENABLE) < 0)) {
                int err = errno;
                if (err == ESRCH) return;
                if (threads.empty() || err == EMFILE || err == ENFILE || err == ENOMEM) {
                    throw std::runtime_error(event.name + " user-only perf_event_open/mmap: " + std::strerror(err));
                }
                // A denied ring mapping can mean the perf locked-memory limit
                // is full. Don't retry once per remaining thread in this scan.
                if (err == EPERM && ring->fd >= 0) available = 0;
                ++unavailable;
                return;
            }
            group.push_back(std::move(ring));
        }
        threads.emplace(tid, std::move(group));
        available -= limits.descriptors;
    }

    void account(Ring& r) {
        uint64_t times[3];
        if (read(r.fd, times, sizeof(times)) == sizeof(times)) {
            enabled += times[1];
            running += times[2];
        }
    }

    void refresh() {
        std::unique_ptr<DIR, int(*)(DIR*)> dir(opendir("/proc/self/task"), closedir);
        if (!dir) throw std::runtime_error("cannot enumerate /proc/self/task");
        std::unordered_set<int> alive;
        int self = syscall(SYS_gettid);
        while (auto* e = readdir(dir.get())) {
            int tid = std::atoi(e->d_name);
            if (tid <= 0) continue;
            alive.insert(tid);
        }
        // Retire exited threads before spending their slots on newcomers.
        for (auto i = threads.begin(); i != threads.end();) {
            if (alive.count(i->first)) { ++i; continue; }
            for (auto& r : i->second) {
                account(*r);
            }
            i = threads.erase(i);
        }
        MemoryLimits limits(events, sysconf(_SC_PAGESIZE));
        size_t available = 0;
        bool checked = false;
        size_t uncovered = 0;
        for (int tid : alive) {
            if (tid == self || threads.count(tid)) continue;
            if (threads.size() < limits.threads) {
                if (!checked) {
                    available = available_descriptors(threads.size() * limits.descriptors);
                    checked = true;
                }
                if (available >= limits.descriptors || threads.empty()) {
                    add(tid, false, limits, available);
                }
            }
            if (!threads.count(tid)) ++uncovered;
        }
        peak_uncovered = std::max(peak_uncovered, uncovered);
        refreshed = now_ns();
    }

    void append(Sampler& sampler, MemorySample& s, MemorySample* data, size_t capacity, size_t& n) {
        ++records;
        // IBS also samples non-memory operations. Count these without filling the batch.
        if (!s.matches(operations)) {
            if (!(s.flags & (MemorySample::LOAD | MemorySample::STORE))) {
                ++other;
            }
            ++filtered;
            return;
        }
        if (n == capacity) {
            ++dropped;
            return;
        }
        if (s.address) {
            auto m = maps.find(s.address);
            if (m) s.data_map = m->id;
            s.flags |= MemorySample::ADDRESS;
            if (raw) s.flags |= MemorySample::RAW;
            else if (m && m->name.front() == '/') {
                s.address = s.address - m->begin + m->offset;
                s.flags |= MemorySample::FILE_OFFSET;
            } else s.address = 0;
        }
        {
            CompiledMethodMap::ReadGuard guard(sampler.compiled_methods());
            auto* m = sampler.compiled_methods().lookup(s.pc);
            if (m && s.pc >= m->code_begin && s.pc < m->code_end()) {
                if (m->compile_id >= 0 && sampler.memory_valid(m->code_begin, s.time)) {
                    s.code_begin = m->code_begin;
                    s.compile_id = m->compile_id;
                } else ++uncertain;
            }
        }
        if (s.code_begin) {
            if (methods.size() < 32768 || methods.count(s.code_begin)) {
                auto& hit = methods[s.code_begin];
                if (hit.first != s.compile_id) hit = {s.compile_id, 0};
                ++hit.second;
            }
        } else {
            if (auto m = maps.find(s.pc)) {
                s.code_map = m->id;
                s.pc = s.pc - m->begin + m->offset;
            } else {
                // The loader may have run on a thread without a perf event.
                if (!maps.truncated) maps_dirty = true;
                ++unmapped_code;
                if (!raw) s.pc = 0;
            }
        }
        data[n++] = s;
    }

    void aux_record(Sampler& sampler, Ring& r, const uint64_t* fields,
                    MemorySample* data, size_t capacity, size_t& n) {
        auto head = __atomic_load_n(&r.meta->aux_head, __ATOMIC_ACQUIRE);
        SpeRange range(fields[0], fields[1], fields[2], head, r.next_aux, r.aux_size);
        if (range.collision) {
            ++collisions;
        }
        if (!range.readable) {
            ++lost;
            r.decoder.reset();
        } else {
#if defined(__aarch64__)
            uint64_t ticks, freq;
            asm volatile("mrs %0, cntfrq_el0" : "=r"(freq));
            asm volatile("isb; mrs %0, cntvct_el0" : "=r"(ticks));
            uint64_t now = now_ns();
            for (uint64_t at = fields[0]; at != range.end; ++at) {
                MemorySample s;
                if (!r.decoder.feed(r.aux[at & (r.aux_size - 1)], s)) continue;
                if (s.time > ticks || !freq) { ++uncertain; continue; }
                uint64_t delta = (static_cast<__uint128_t>(ticks - s.time) * 1000000000) / freq;
                if (delta > now) { ++uncertain; continue; }
                s.time = now - delta;
                s.tid = r.tid;
                append(sampler, s, data, capacity, n);
            }
#endif
        }
        r.next_aux = range.end;
        __atomic_store_n(&r.meta->aux_tail, range.end, __ATOMIC_RELEASE);
        if (range.truncated) {
            // Linux disables a truncated AUX event. Return the space before restarting it.
            ++truncated;
            r.decoder.reset();
            if (!stopped && r.control(PERF_EVENT_IOC_ENABLE) < 0 && errno != ESRCH) {
                throw std::runtime_error("cannot resume Arm SPE after truncation");
            }
        }
    }

    void consume(Sampler& sampler, Ring& r, MemorySample* data, size_t capacity, size_t& n) {
        auto head = __atomic_load_n(&r.meta->data_head, __ATOMIC_ACQUIRE);
        uint64_t at = r.meta->data_tail;
        if (head - at > r.size) { ++lost; at = head; }
        while (at < head) {
            perf_event_header header{};
            r.copy(at, &header, sizeof(header));
            if (header.size < sizeof(header) || header.size > head - at) { ++lost; at = head; break; }
            uint64_t v[7]{};
            r.copy(at + sizeof(header), v, std::min(sizeof(v), header.size - sizeof(header)));
            at += header.size;
            if (header.type == PERF_RECORD_LOST) lost += v[1];
            else if (header.type == PERF_RECORD_LOST_SAMPLES) lost += v[0];
            else if (header.type == PERF_RECORD_THROTTLE) ++throttle;
            else if (header.type == PERF_RECORD_MMAP) maps_dirty = true;
            else if (header.type == PERF_RECORD_AUX && r.aux && header.size >= 32)
                aux_record(sampler, r, v, data, capacity, n);
            else if (header.type == PERF_RECORD_SAMPLE) {
                MemorySample sample;
                if (!r.aux && decode_memory_sample(header, v, sample)) {
                    append(sampler, sample, data, capacity, n);
                } else {
                    ++dropped;
                }
            }
        }
        __atomic_store_n(&r.meta->data_tail, at, __ATOMIC_RELEASE);
    }
};
#else
struct MemorySampler::State {};
#endif

MemorySampler::MemorySampler() : state_(new State) {}
MemorySampler::~MemorySampler() = default;

std::string MemorySampler::start(int period, int operations, int latency, bool raw, bool probe) {
#if defined(__linux__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    State& s = *state_;
    s.events = MemoryPmu().discover(period, operations, latency);
    // One notification per executable mapping, even with separate load/store rings.
    s.events.front().attr.mmap = 1;
    s.operations = operations;
    s.raw = raw;
    if (probe) {
        size_t available = available_descriptors();
        s.add(syscall(SYS_gettid), true, MemoryLimits(s.events, sysconf(_SC_PAGESIZE)), available);
    } else {
        s.mappings();
        s.refresh();
    }
    if (s.threads.empty()) throw std::runtime_error("no eligible threads for memory sampling");
    std::string result;
    for (auto& e : s.events) result += e.name + " ";
    return result + "user only, period=" + std::to_string(period) +
            (operations == 1 ? " load" : operations == 2 ? " store" : " load,store") +
            (raw ? " raw addresses" : " addresses redacted");
#else
    throw std::runtime_error("memory sampling needs little-endian Linux x86-64 or AArch64");
#endif
}

void MemorySampler::disable() {
#if defined(__linux__)
    // A failed final drain can also take the abort path. Account each ring once.
    if (state_->stopped) {
        return;
    }
    state_->stopped = true;
    for (auto& entry : state_->threads)
        for (auto& r : entry.second) {
            r->control(PERF_EVENT_IOC_DISABLE);
            state_->account(*r);
        }
#endif
}

void MemorySampler::release() {
#if defined(__linux__)
    disable();
    state_->threads.clear();
#endif
}

size_t MemorySampler::drain(Sampler& sampler, MemorySample* data, size_t capacity) {
    size_t n = 0;
#if defined(__linux__)
    if (state_->drain_failure) std::rethrow_exception(state_->drain_failure);
    try {
        // Rotate the starting thread so full batches don't starve the same workers.
        auto& threads = state_->threads;
        auto it = threads.find(state_->first_tid);
        if (it == threads.end()) it = threads.begin();
        for (size_t left = threads.size(); left > 0; --left) {
            size_t before = n;
            for (auto& r : it->second) state_->consume(sampler, *r, data, capacity, n);
            if (++it == threads.end()) it = threads.begin();
            if (before == 0 && n > 0) state_->first_tid = it->first;
        }
        if (state_->stopped) {
            threads.clear();
        } else {
            auto now = now_ns();
            if (sampler.memory_threads_changed.exchange(false) || now - state_->refreshed >= 250000000) {
                state_->refresh();
            }
            if (state_->maps_dirty && now >= state_->next_map_refresh) {
                state_->mappings();
                state_->next_map_refresh = now + 250000000;
            }
        }
    } catch (const std::exception&) {
        // A JNI exception would discard the records we just consumed. Stop now,
        // hand the batch to the writer, then fail the next (possibly final) drain.
        if (!n || state_->stopped) throw;
        state_->drain_failure = std::current_exception();
        release();
    }
#endif
    return n;
}

std::vector<int64_t> MemorySampler::touched() {
    std::vector<int64_t> result;
#if defined(__linux__)
    for (auto& [base, hit] : state_->methods) {
        result.push_back(base);
        result.push_back(hit.first);
        result.push_back(hit.second);
    }
    state_->methods.clear();
#endif
    return result;
}

std::vector<std::string> MemorySampler::metadata() {
    std::vector<std::string> result;
#if defined(__linux__)
    State& s = *state_;
    auto recorded_maps = s.maps.last_id;
    s.mappings();
    result.push_back("records=" + std::to_string(s.records) + " other=" + std::to_string(s.other) +
            " filtered=" + std::to_string(s.filtered) + " lost=" + std::to_string(s.lost) +
            " dropped=" + std::to_string(s.dropped) + " throttles=" + std::to_string(s.throttle) +
            " auxCollisions=" + std::to_string(s.collisions) + " auxTruncated=" + std::to_string(s.truncated) +
            " failedOpens=" + std::to_string(s.unavailable) + " peakUncovered=" + std::to_string(s.peak_uncovered) +
            " unmappedCode=" + std::to_string(s.unmapped_code) + " mapsTruncated=" + std::to_string(s.maps.truncated) +
            " mapsFailed=" + std::to_string(s.maps.failed) +
            " uncertain=" + std::to_string(s.uncertain) +
            " enabledNs=" + std::to_string(s.enabled) + " runningNs=" + std::to_string(s.running));
    result.push_back("[unknown]");
    result.resize(recorded_maps + 2, "[changed]");
    for (const auto& m : s.maps.ranges) {
        if (m.id > recorded_maps) continue;
        auto& label = result[m.id + 1];
        label = m.name;
        if (s.raw) label += "\t" + std::to_string(m.begin) + "\t" + std::to_string(m.offset);
    }
#endif
    return result;
}
}  // namespace instructive

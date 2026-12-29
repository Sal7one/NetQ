#include "netq/device_traffic_sampler.h"
#include "netq/netq.h"

#include <cstdio>
#include <cstdlib>
#include <new>

// In this executable only, count ordinary scalar new on the calling thread.
struct Counts { std::size_t calls, bytes; };
static thread_local Counts counts{};

void* operator new(std::size_t n) {
    auto* p = std::malloc(n ? n : 1);
    if (!p) throw std::bad_alloc();
    ++counts.calls;
    counts.bytes += n;
    return p;
}

void* operator new(std::size_t n, const std::nothrow_t&) noexcept {
    try { return ::operator new(n); }
    catch (...) { return nullptr; }
}

void operator delete(void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { std::free(p); }

int main() {
    const auto config = netq_config_defaults();
    counts = {};
    auto* m = netq_monitor_create(&config);
    const auto create = counts;
    if (!m || !create.calls) {
        std::fprintf(stderr, "Failed to observe monitor allocation\n");
        return 1;
    }
    netq::DeviceTrafficSampler sampler(config.sampling.max_duration_ms);
    sampler.update(0, 0, 0);
    netq_monitor_reset_at(m, 0);
    counts = {};
    int64_t rx = 0;
    for (int i = 1; i <= 10000; ++i) {
        const auto w = sampler.update(rx += 150000 + i, 0, i * 1000);
        const NetqSample sample{w.rx_bytes, w.duration_ms, w.at_ms};
        if (!netq_monitor_record(m, &sample) || netq_monitor_current(m).sample_count != i) return 1;
    }
    const auto updates = counts;
    netq_monitor_destroy(m);
    std::printf("scalar new (calls/bytes): create %zu/%zu, 10000 counter+record+current %zu/%zu\n",
                create.calls, create.bytes, updates.calls, updates.bytes);
}

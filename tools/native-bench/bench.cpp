#include "netq/device_traffic_sampler.h"
#include "netq/netq.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <time.h>

namespace {
using Status = netq::TrafficWindowStatus;

void check(bool ok, const char* name) {
    if (!ok) {
        std::fprintf(stderr, "Unexpected NetQ result: %s\n", name);
        std::exit(1);
    }
}

int64_t cpuNs() {
    timespec ts{};
    check(clock_gettime(CLOCK_THREAD_CPUTIME_ID, &ts) == 0, "thread CPU time");
    return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

int64_t elapsedNs() {
    using namespace std::chrono;
    return duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
}

// Exclude descheduling from batch cost, but not from individual elapsed latencies.
template<int Batch = 16384, int Repeats = 101, class Step>
void measure(const char* name, Step step) {
    constexpr auto now = Batch == 1 ? elapsedNs : cpuNs;
    std::array<double, Repeats> ns{};
    for (int i = 0; i < 32768; ++i) check(step(), name);
    for (auto& elapsed : ns) {
        const auto start = now();
        for (int i = 0; i < Batch; ++i) check(step(), name);
        elapsed = static_cast<double>(now() - start) / Batch;
    }
    std::sort(ns.begin(), ns.end());
    if (Batch > 1) check(ns[Repeats / 2] > 0, "batch timer resolution");
    std::printf("%s\t%.2f\t%.2f\n", name, ns[Repeats / 2], ns[(Repeats - 1) * 95 / 100]);
}
}  // namespace

int main() {
    const auto config = netq_config_defaults();
    std::unique_ptr<NetqMonitor, decltype(&netq_monitor_destroy)> owner(
        netq_monitor_create(&config), netq_monitor_destroy);
    auto* m = owner.get();
    check(m != nullptr, "create");
    int64_t at = 0;
    netq_monitor_reset_at(m, at);
    int count = 0;
    auto record = [&](bool fixed) {
        // Long enough plateaus to exercise transitions, with within-band variation.
        constexpr int rates[] = {100, 8000, 350, 1200};
        const int rate = fixed ? 1200 : rates[(count / 128) % 4] + count % 32;
        at += 1000;
        ++count;
        const NetqSample sample{rate * 125, 1000, at};
        return netq_monitor_record(m, &sample) == 1;
    };
    auto read = [&] {
        const auto r = netq_monitor_current(m);
        return r.sample_count == count && r.last_updated_ms == at && std::isfinite(r.estimated_kbps);
    };
    auto update = [&] { return record(false) && read(); };

    measure("record_fixed", [&] { return record(true); });
    check(read() && netq_monitor_current(m).quality == NETQ_QUALITY_GOOD, "fixed report");
    int64_t attempt = at;
    measure("record_rejected", [&] {
        const NetqSample sample{7999, 1000, attempt += 1000};
        return netq_monitor_record(m, &sample) == 0;
    });
    check(read(), "rejected samples changed report");
    at = attempt;
    measure("record_varied", [&] { return record(false); });
    measure("current", read);
    measure("record+current", update);
    measure("hint+current", [&] {
        netq_monitor_hint_link_kbps(m, 5000, ++at);
        return read();
    });

    netq::DeviceTrafficSampler counters(config.sampling.max_duration_ms);
    int64_t rx = 0, tx = 0, tick = 0;
    check(counters.update(rx, tx, tick).status == Status::Baseline, "counter baseline");
    measure("counter_active", [&] {
        const auto w = counters.update(rx += 150000, tx += 1024, tick += 1000);
        return w.status == Status::Window && w.rx_bytes == 150000 && w.tx_bytes == 1024 &&
               w.duration_ms == 1000;
    });
    measure("counter_idle", [&] {
        return counters.update(rx, tx, tick += 1000).status == Status::Idle;
    });

    measure<1, 10001>("single_clock", [] { return true; });
    measure<1, 10001>("single_record+current", update);
    auto reset = [&] {
        netq_monitor_reset_at(m, ++at);
        const auto r = netq_monitor_current(m);
        return r.quality == NETQ_QUALITY_UNKNOWN && r.sample_count == 0 &&
               std::isnan(r.estimated_kbps) && r.last_updated_ms == at;
    };
    measure("reset+current", reset);
    measure<1, 10001>("single_reset+current", reset);
}

#include "netq/netq.h"
#include "netq/device_traffic_sampler.h"
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>
#include <thread>
#include <vector>

#define CHECK(condition) do { if (!(condition)) { \
  std::cerr << __FILE__ << ':' << __LINE__ << ": " << #condition << '\n'; \
  std::abort(); } } while (false)

static NetqSample sample(int kbps, int64_t at) {
  return NetqSample{static_cast<int64_t>(kbps) * 125, 1000, at};
}

static void ema_tests() {
  CHECK(netq_ema_create(std::numeric_limits<double>::quiet_NaN()) == nullptr);
  CHECK(netq_ema_create(1.0) == nullptr);
  auto* ema = netq_ema_create(0.5);
  CHECK(std::isnan(netq_ema_current(ema)));
  CHECK(std::abs(netq_ema_add_sample(ema, 100) - 100) < 1e-9);
  CHECK(std::abs(netq_ema_add_sample(ema, 400) - 200) < 1e-9);
  CHECK(std::abs(netq_ema_add_sample(ema, 1600) - std::sqrt(320000.0)) < 1e-9);
  const double before = netq_ema_current(ema);
  for (double bad : {0.0, -1.0, std::numeric_limits<double>::infinity(),
                     std::numeric_limits<double>::quiet_NaN()}) {
    CHECK(std::isnan(netq_ema_add_sample(ema, bad)));
    CHECK(netq_ema_samples_seen(ema) == 3 && netq_ema_current(ema) == before);
  }
  netq_ema_reset(ema);
  CHECK(netq_ema_samples_seen(ema) == 0 && std::isnan(netq_ema_current(ema)));
  CHECK(netq_ema_add_sample(ema, 550) == 550);
  netq_ema_destroy(ema);
  ema = netq_ema_create(std::numeric_limits<double>::denorm_min());
  CHECK(ema != nullptr);
  CHECK(netq_ema_add_sample(ema, 100) == 100);
  CHECK(std::abs(netq_ema_add_sample(ema, 400) - 200) < 1e-9);
  netq_ema_destroy(ema);

  // A weighted sum can round above log(DBL_MAX) even for two finite inputs.
  ema = netq_ema_create(0.43);
  const double max = std::numeric_limits<double>::max();
  for (int i = 0; i < 10; ++i) {
    const auto rate = netq_ema_add_sample(ema, i % 2 ? max : std::nextafter(max, 0.0));
    CHECK(std::isfinite(rate) && rate > max * 0.99);
  }
  netq_ema_destroy(ema);
}

static void classifier_tests() {
  auto config = netq_config_defaults();
  auto* h = netq_hysteresis_create(20);
  CHECK(netq_hysteresis_create(std::numeric_limits<double>::quiet_NaN()) == nullptr);
  auto* c = netq_classifier_create(&config.thresholds, h, 1);
  CHECK(netq_classifier_classify(c, 5000, 1, 1) == NETQ_QUALITY_EXCELLENT);
  // A multi-band downgrade must cross the boundary entering its target band.
  CHECK(netq_classifier_classify(c, 149, 1, 1) == NETQ_QUALITY_EXCELLENT);
  CHECK(netq_classifier_classify(c, 110, 1, 1) == NETQ_QUALITY_POOR);
  CHECK(netq_classifier_classify(c, 2499, 1, 1) == NETQ_QUALITY_POOR);
  CHECK(netq_classifier_classify(c, 2501, 1, 1) == NETQ_QUALITY_EXCELLENT);
  netq_classifier_destroy(c);
  netq_hysteresis_destroy(h);
}

static void monitor_tests() {
  auto config = netq_config_defaults();
  const struct { int rate; NetqConnectionQuality quality; } boundaries[] = {
    {150, NETQ_QUALITY_MODERATE}, {550, NETQ_QUALITY_GOOD}, {2000, NETQ_QUALITY_EXCELLENT},
  };
  for (auto boundary : boundaries) {
    auto* monitor = netq_monitor_create(&config);
    for (int i = 1; i <= 3; ++i) {
      auto input = sample(boundary.rate, i * 1000);
      CHECK(netq_monitor_record(monitor, &input));
    }
    CHECK(netq_monitor_current(monitor).quality == boundary.quality);
    netq_monitor_destroy(monitor);
  }

  config.estimator.decay_constant = 0.9;
  config.hysteresis.hysteresis_percent = 0;
  config.classifier.samples_to_confirm_change = 3;
  auto* m = netq_monitor_create(&config);
  CHECK(m != nullptr);
  CHECK(netq_monitor_current(m).last_updated_ms > 0);
  for (int i = 0; i < 3; ++i) {
    auto s = sample(100, 1000 + i);
    CHECK(netq_monitor_record(m, &s));
  }
  CHECK(netq_monitor_current(m).quality == NETQ_QUALITY_POOR);
  auto s = sample(10000, 2000);
  CHECK(netq_monitor_record(m, &s));
  for (int i = 0; i < 50; ++i) netq_monitor_hint_link_kbps(m, 10000, 2000 + i);
  CHECK(netq_monitor_current(m).quality == NETQ_QUALITY_POOR);
  s = sample(10000, 2100);
  CHECK(netq_monitor_record(m, &s));
  CHECK(netq_monitor_current(m).quality == NETQ_QUALITY_POOR);
  s.at_ms = 2200;
  CHECK(netq_monitor_record(m, &s));
  CHECK(netq_monitor_current(m).quality == NETQ_QUALITY_EXCELLENT);

  netq_monitor_reset_at(m, 100000);
  CHECK(netq_monitor_current(m).sample_count == 0);
  for (int i = 0; i < 50; ++i) {
    s = sample(100, 100000 + i);
    CHECK(netq_monitor_record(m, &s));
  }
  CHECK(std::abs(netq_monitor_current(m).stability - 1.0) < 1e-12);
  s = sample(100, 1);
  s.bytes = 0;
  CHECK(!netq_monitor_record(m, &s));
  CHECK(netq_monitor_current(m).sample_count == 50);
  s = sample(100, -1);
  CHECK(!netq_monitor_record(m, &s));
  s = sample(100, 99000);
  CHECK(netq_monitor_record(m, &s));
  CHECK(netq_monitor_current(m).last_updated_ms == 100049);
  s = sample(100, 1);
  CHECK(netq_monitor_record(m, &s));
  CHECK(netq_monitor_current(m).sample_count == 1);
  CHECK(netq_monitor_current(m).last_updated_ms == 1);
  netq_monitor_destroy(m);
  config.sampling.min_bits_per_ms = std::numeric_limits<double>::quiet_NaN();
  CHECK(netq_monitor_create(&config) == nullptr);
}

static void stability_tests() {
  auto config = netq_config_defaults();
  auto* m = netq_monitor_create(&config);
  CHECK(m != nullptr);
  std::vector<double> recent;
  for (int i = 0; i < 108; ++i) {
    if (i == 47) {
      netq_monitor_reset_at(m, i);
      recent.clear();
    }
    // Fill the ring with a constant rate after reset, then leave the plateau.
    auto s = sample(i >= 47 && i < 74 ? 550 : 100 + (i * 347) % 1200, i);
    CHECK(netq_monitor_record(m, &s));
    const auto report = netq_monitor_current(m);
    recent.push_back(report.estimated_kbps);
    if (recent.size() > 20) recent.erase(recent.begin());
    double expected = 0.0;
    if (recent.size() >= 4) {
      double sum = 0.0, variance = 0.0;
      for (double x : recent) sum += x;
      const double mean = sum / recent.size();
      for (double x : recent) variance += (x - mean) * (x - mean);
      expected = std::max(0.0, 1.0 - std::sqrt(variance / recent.size()) / mean);
    }
    CHECK(std::abs(report.stability - expected) < 1e-12);
    netq_monitor_hint_link_kbps(m, 1000, i);
    const auto hinted = netq_monitor_current(m);
    CHECK(hinted.quality == report.quality && hinted.sample_count == report.sample_count);
    CHECK(hinted.stability == report.stability && hinted.estimated_kbps == report.estimated_kbps);
    CHECK(std::abs(hinted.confidence - std::min(1.0, report.confidence + 0.05)) < 1e-12);
    netq_monitor_hint_link_kbps(m, 0, i);
    CHECK(netq_monitor_current(m).confidence == report.confidence);
  }
  netq_monitor_destroy(m);
}

static void bounds_tests() {
  auto config = netq_config_defaults();
  auto* m = netq_monitor_create(&config);
  CHECK(m != nullptr);
  const auto max = std::numeric_limits<int64_t>::max();
  const NetqSample valid{max, 50, max};
  CHECK(netq_monitor_record(m, &valid));
  const auto before = netq_monitor_current(m);
  CHECK(before.estimated_kbps == static_cast<double>(max) * 8.0 / 50.0);
  const NetqSample invalid[] = {
    {-1, 50, 0}, {7999, 50, 0}, {8000, 0, 0}, {8000, 49, 0},
    {max, 30001, 0}, {8000, 6401, 0}, {8000, 50, -1},
  };
  for (const auto& s : invalid) CHECK(!netq_monitor_record(m, &s));
  netq_monitor_hint_link_kbps(m, 1000, -1);
  auto report = netq_monitor_current(m);
  CHECK(report.last_updated_ms == max && report.sample_count == 1);
  CHECK(report.estimated_kbps == before.estimated_kbps && report.confidence == before.confidence);

  netq_monitor_hint_link_kbps(m, 1000, max - 15000);
  CHECK(netq_monitor_current(m).confidence == before.confidence + 0.05);
  netq_monitor_hint_link_kbps(m, 1000, max - 15001);
  CHECK(netq_monitor_current(m).confidence == before.confidence);
  netq_monitor_hint_link_kbps(m, 1000, max - 30000);
  CHECK(netq_monitor_current(m).sample_count == 1);
  netq_monitor_hint_link_kbps(m, 1000, 0);
  report = netq_monitor_current(m);
  CHECK(report.last_updated_ms == 0 && report.sample_count == 0 && std::isnan(report.estimated_kbps));
  CHECK(report.quality == NETQ_QUALITY_UNKNOWN && report.stability == 0 && report.confidence == 0);
  const NetqSample floor{8000, 6400, 0};
  CHECK(netq_monitor_record(m, &floor));
  CHECK(netq_monitor_current(m).estimated_kbps == 10.0);
  netq_monitor_destroy(m);
}

static void concurrent_tests() {
  CHECK(netq_monitor_create(nullptr) == nullptr);
  CHECK(std::strstr(netq_last_error(), "config is null"));
  std::thread other([] {
    auto bad = netq_config_defaults();
    bad.sampling.min_duration_ms = 0;
    CHECK(netq_monitor_create(&bad) == nullptr);
    CHECK(std::strstr(netq_last_error(), "sampling"));
  });
  other.join();
  CHECK(std::strstr(netq_last_error(), "config is null"));
  auto config = netq_config_defaults();
  auto* m = netq_monitor_create(&config);
  CHECK(m != nullptr);
  CHECK(netq_last_error()[0] == '\0');
  std::vector<std::thread> workers;
  for (int worker = 0; worker < 4; ++worker) {
    workers.emplace_back([m, worker] {
      for (int i = 0; i < 1000; ++i) {
        auto s = sample(100 + worker * 100, 100000 + i);
        CHECK(netq_monitor_record(m, &s));
        netq_monitor_hint_link_kbps(m, 1000, s.at_ms);
        const auto r = netq_monitor_current(m);
        CHECK((r.sample_count == 0) == std::isnan(r.estimated_kbps));
        CHECK((r.sample_count < 3) == (r.quality == NETQ_QUALITY_UNKNOWN));
        CHECK(r.confidence >= 0 && r.confidence <= 1 && r.stability >= 0 && r.stability <= 1);
        if (i % 100 == 0) netq_monitor_reset_at(m, s.at_ms);
      }
    });
  }
  for (auto& worker : workers) worker.join();
  // Destroy is a caller-owned lifetime boundary, never concurrent with C calls.
  netq_monitor_destroy(m);
}

static void traffic_sampler_tests() {
  using Status = netq::TrafficWindowStatus;
  netq::DeviceTrafficSampler s(30000);
  CHECK(s.update(1000000, 500000, 1000).status == Status::Baseline);
  auto w = s.update(1012500, 506250, 2000);
  CHECK(w.status == Status::Window && w.rx_bytes == 12500 && w.tx_bytes == 6250 && w.duration_ms == 1000);
  w = s.update(1012500, 506250, 3000);
  CHECK(w.status == Status::Idle && w.duration_ms == 1000 && w.rx_bytes == 0 && w.tx_bytes == 0);
  CHECK(s.update(1017500, 506250, 3000).status == Status::Waiting);
  w = s.update(1022500, 506250, 4000);
  CHECK(w.rx_bytes == 10000 && w.duration_ms == 1000);
  // A duplicate tick defers the window, but a later decrease still invalidates it.
  CHECK(s.update(1032500, 506250, 4000).status == Status::Waiting);
  CHECK(s.update(1023500, 506250, 4500).status == Status::CounterReset);
  CHECK(s.update(1, 1, 5000).status == Status::CounterReset);
  CHECK(s.update(10, 10, 1).status == Status::ClockReset);
  CHECK(s.update(100, 100, 31002).status == Status::SamplingGap);
  CHECK(s.update(-1, 100, 32000).status == Status::Unsupported);
  CHECK(s.update(200, 200, 33000).status == Status::Baseline);
  s.reset();
  CHECK(s.update(5000000, 5000000, 34000).status == Status::Baseline);
  const auto max = std::numeric_limits<int64_t>::max();
  s.reset();
  CHECK(s.update(0, 0, 0).status == Status::Baseline);
  w = s.update(max, max, 1);
  CHECK(w.rx_bytes == max && w.tx_bytes == max);
  CHECK(s.update(max, max, max).status == Status::SamplingGap);
  CHECK(s.update(0, 0, 0).status == Status::ClockReset);
  CHECK(s.update(0, 500, 0).status == Status::Waiting);
  CHECK(s.update(0, 250, 0).status == Status::CounterReset);
  w = s.update(0, 500, 30000);
  CHECK(w.status == Status::Window && w.tx_bytes == 250 && w.rx_bytes == 0 && w.duration_ms == 30000);
  CHECK(s.update(100, 1000, 60001).status == Status::SamplingGap);
  w = s.update(110, 1000, 60002);
  CHECK(w.status == Status::Window && w.rx_bytes == 10 && w.tx_bytes == 0 && w.duration_ms == 1);
  CHECK(s.update(110, -1, 60003).status == Status::Unsupported);
  CHECK(s.update(1, 1, 0).status == Status::Baseline);
  CHECK(s.update(2, 2, -1).status == Status::Unsupported);
  CHECK(s.update(0, 0, 0).status == Status::Baseline);
}

int main() {
  ema_tests();
  classifier_tests();
  monitor_tests();
  stability_tests();
  bounds_tests();
  concurrent_tests();
  traffic_sampler_tests();
  std::cout << "7 native regression groups passed\n";
}

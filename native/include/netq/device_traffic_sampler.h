#pragma once

#include <cstdint>

namespace netq {

// Numeric values are part of the Android JNI bridge, not the public C monitor API.
enum class TrafficWindowStatus : int64_t {
  Baseline = 0, Window = 1, Idle = 2, CounterReset = 3,
  Unsupported = 4, ClockReset = 5, SamplingGap = 6, Waiting = 7,
};

struct TrafficWindow {
  TrafficWindowStatus status;
  int64_t at_ms;
  int64_t duration_ms = 0;
  int64_t rx_bytes = 0;
  int64_t tx_bytes = 0;
};

// Single-owner object. The Kotlin wrapper serializes updates, reset, and destruction.
class DeviceTrafficSampler {
 public:
  explicit DeviceTrafficSampler(int64_t max_gap_ms) : max_gap_ms_(max_gap_ms) {}
  TrafficWindow update(int64_t rx, int64_t tx, int64_t at_ms);
  void reset() { has_baseline_ = false; }

 private:
  int64_t max_gap_ms_;
  bool has_baseline_ = false;
  int64_t rx_ = 0, tx_ = 0, at_ = 0;
  int64_t last_rx_ = 0, last_tx_ = 0;
};

}  // namespace netq

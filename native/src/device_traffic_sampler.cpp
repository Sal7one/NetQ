#include "netq/device_traffic_sampler.h"

namespace netq {

TrafficWindow DeviceTrafficSampler::update(int64_t rx, int64_t tx, int64_t at_ms) {
  if (rx < 0 || tx < 0 || at_ms < 0) {
    reset();
    return {TrafficWindowStatus::Unsupported, at_ms};
  }
  TrafficWindow result{TrafficWindowStatus::Baseline, at_ms};
  if (has_baseline_) {
    const int64_t elapsed = at_ms - at_;  // both timestamps are non-negative
    if (elapsed < 0) result.status = TrafficWindowStatus::ClockReset;
    else if (rx < last_rx_ || tx < last_tx_) result.status = TrafficWindowStatus::CounterReset;
    else if (elapsed == 0) {
      // Same-tick reads advance reset detection, not the window baseline.
      last_rx_ = rx;
      last_tx_ = tx;
      return {TrafficWindowStatus::Waiting, at_ms};
    } else if (elapsed > max_gap_ms_) result.status = TrafficWindowStatus::SamplingGap;
    else if (rx == rx_ && tx == tx_) {
      at_ = at_ms;
      return {TrafficWindowStatus::Idle, at_ms, elapsed};
    } else {
      result = {TrafficWindowStatus::Window, at_ms, elapsed, rx - rx_, tx - tx_};
    }
  }
  last_rx_ = rx_ = rx;
  last_tx_ = tx_ = tx;
  at_ = at_ms;
  has_baseline_ = true;
  return result;
}

}  // namespace netq

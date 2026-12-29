#include "netq/netq.h"

#include <cmath>
#include <new>
#include <algorithm>
#include <limits>
#include <mutex>
#include <chrono>

static constexpr int RECENT_WINDOW_SIZE = 20;
static constexpr int MIN_STABILITY_SAMPLES = 4;
static constexpr int MIN_SAMPLES_FOR_CLASSIFICATION = 3;

static constexpr int64_t MAX_CLOCK_ROLLBACK_MS = 30000;

static int64_t current_time_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

void netq__set_last_error(const char* msg);

struct NetqMonitor {
    mutable std::mutex mu;
    NetqConfig       config;
    NetqLogEma*      ema;
    NetqHysteresis*  hysteresis;
    NetqClassifier*  classifier;

    // Recent EMA values for stability calculation
    double recent[RECENT_WINDOW_SIZE];
    int    recent_head;   // next write position (circular)
    int    recent_count;

    // Link hint
    int     link_hint_kbps;
    int64_t link_hint_at_ms;
    int64_t last_observed_ms = 0;
    bool has_observed_time = false;

    // Cached report
    NetqReport last_report;

    NetqMonitor()
        : ema(nullptr)
        , hysteresis(nullptr)
        , classifier(nullptr)
        , recent_head(0)
        , recent_count(0)
        , link_hint_kbps(0)
        , link_hint_at_ms(0)
    {
        for (int i = 0; i < RECENT_WINDOW_SIZE; i++) recent[i] = 0.0;
        last_report = {};
        last_report.quality = NETQ_QUALITY_UNKNOWN;
        last_report.estimated_kbps = std::numeric_limits<double>::quiet_NaN();
        last_report.last_updated_ms = current_time_ms();
    }

    ~NetqMonitor() {
        netq_classifier_destroy(classifier);
        netq_hysteresis_destroy(hysteresis);
        netq_ema_destroy(ema);
    }

    void push_recent(double v) {
        recent[recent_head] = v;
        recent_head = (recent_head + 1) % RECENT_WINDOW_SIZE;
        if (recent_count < RECENT_WINDOW_SIZE) recent_count++;
    }

    double stability() const {
    if (recent_count < MIN_STABILITY_SAMPLES) return 0.0;

    // Walk ring-buffer in logical order to avoid including stale/unused slots.
    const int start = (recent_head - recent_count + RECENT_WINDOW_SIZE) % RECENT_WINDOW_SIZE;

    double sum = 0.0;
    for (int i = 0; i < recent_count; i++) {
        const int idx = (start + i) % RECENT_WINDOW_SIZE;
        sum += recent[idx];
    }
    double mean = sum / recent_count;
    if (mean < 1e-6) mean = 1e-6;

    double var_sum = 0.0;
    for (int i = 0; i < recent_count; i++) {
        const int idx = (start + i) % RECENT_WINDOW_SIZE;
        double d = recent[idx] - mean;
        var_sum += d * d;
    }
    double std_dev = std::sqrt(var_sum / recent_count);
    double cv = std_dev / mean;
    if (cv > 5.0) cv = 5.0;

    double s = 1.0 - cv;
    return std::max(0.0, std::min(1.0, s));
}

    double confidence(int sample_count, double stab, int64_t now_ms) const {
        if (sample_count <= 0) return 0.0;

        double n_factor = static_cast<double>(sample_count) / 20.0;
        if (n_factor > 1.0) n_factor = 1.0;

        double conf = 0.65 * n_factor + 0.35 * stab;

        // Slight bump if link hint is fresh
        if (link_hint_kbps > 0 && now_ms >= link_hint_at_ms && (now_ms - link_hint_at_ms) <= 15000) {
            conf += 0.05;
        }

        return std::max(0.0, std::min(1.0, conf));
    }

    void reset(int64_t at_ms) {
        netq_ema_reset(ema);
        netq_classifier_reset(classifier);
        recent_head = 0;
        recent_count = 0;
        link_hint_kbps = 0;
        link_hint_at_ms = 0;
        last_observed_ms = at_ms;
        has_observed_time = true;
        last_report = {};
        last_report.quality = NETQ_QUALITY_UNKNOWN;
        last_report.estimated_kbps = std::numeric_limits<double>::quiet_NaN();
        last_report.last_updated_ms = at_ms;
    }

    void observe_time(int64_t at_ms) {
        if (has_observed_time && at_ms < last_observed_ms &&
            last_observed_ms - at_ms > MAX_CLOCK_ROLLBACK_MS) reset(at_ms);
        last_observed_ms = has_observed_time ? std::max(last_observed_ms, at_ms) : at_ms;
        has_observed_time = true;
    }

    void refresh_report(int64_t now_ms, bool classify_sample = false) {
        double est = netq_ema_current(ema);
        int has_est = std::isnan(est) ? 0 : 1;
        int sc = netq_ema_samples_seen(ema);
        int min_met = sc >= MIN_SAMPLES_FOR_CLASSIFICATION ? 1 : 0;

        double stab = stability();
        NetqConnectionQuality q = classify_sample ? netq_classifier_classify(
            classifier, est, has_est, min_met) : netq_classifier_current(classifier);
        double conf = confidence(sc, stab, now_ms);

        last_report.quality = q;
        last_report.estimated_kbps = has_est ? est : std::numeric_limits<double>::quiet_NaN();
        last_report.confidence = conf;
        last_report.stability = stab;
        last_report.sample_count = sc;
        last_report.last_updated_ms = now_ms;
    }
};

/* ── Helpers ───────────────────────────────────────────────────── */

static bool accept_sample(const NetqSamplingConfig* sc, const NetqSample* s) {
    if (s->at_ms < 0 || s->bytes <= 0) return false;
    if (s->bytes < sc->min_bytes_per_sample) return false;
    if (s->duration_ms < sc->min_duration_ms) return false;
    if (s->duration_ms > sc->max_duration_ms) return false;
    return true;
}

static double sample_to_kbps(int64_t bytes, int64_t duration_ms) {
    // kbps = (bytes * 8) / duration_ms  [since bits/ms == kbps]
    return (static_cast<double>(bytes) * 8.0) / static_cast<double>(duration_ms);
}

/* ── Public API ────────────────────────────────────────────────── */

extern "C" {

NetqConfig netq_config_defaults(void) {
    NetqConfig c = {};
    c.thresholds.poor_max_kbps     = 150;
    c.thresholds.moderate_max_kbps = 550;
    c.thresholds.good_max_kbps     = 2000;
    c.sampling.min_bytes_per_sample = 8000;
    c.sampling.min_duration_ms      = 50;
    c.sampling.max_duration_ms      = 30000;
    c.sampling.min_bits_per_ms      = 10.0;
    c.estimator.decay_constant      = 0.05;
    c.hysteresis.hysteresis_percent = 20.0;
    c.classifier.samples_to_confirm_change = 5;
    return c;
}

NetqMonitor* netq_monitor_create(const NetqConfig* config) {
    if (!config) {
        netq__set_last_error("netq_monitor_create: config is null");
        return nullptr;
    }

    // Validate config (fail-fast; avoids UB / nonsense behavior).
    const auto& t = config->thresholds;
    if (!(t.poor_max_kbps > 0 &&
          t.poor_max_kbps < t.moderate_max_kbps &&
          t.moderate_max_kbps < t.good_max_kbps)) {
        netq__set_last_error("invalid thresholds: require 0 < poor < moderate < good (kbps)");
        return nullptr;
    }
    const auto& s = config->sampling;
    if (s.min_bytes_per_sample < 0 ||
        s.min_duration_ms <= 0 ||
        s.max_duration_ms <= 0 ||
        s.min_duration_ms > s.max_duration_ms) {
        netq__set_last_error("invalid sampling config: durations or bytes");
        return nullptr;
    }
    if (!std::isfinite(s.min_bits_per_ms) || s.min_bits_per_ms < 0.0) {
        netq__set_last_error("invalid minimum throughput: require finite and >= 0");
        return nullptr;
    }
    if (!(config->estimator.decay_constant > 0.0 && config->estimator.decay_constant < 1.0)) {
        netq__set_last_error("invalid estimator decay_constant: require (0,1)");
        return nullptr;
    }
    if (!(config->hysteresis.hysteresis_percent >= 0.0 && config->hysteresis.hysteresis_percent < 99.0)) {
        netq__set_last_error("invalid hysteresis_percent: require [0,99)");
        return nullptr;
    }
    if (config->classifier.samples_to_confirm_change < 1) {
        netq__set_last_error("invalid samples_to_confirm_change: require >= 1");
        return nullptr;
    }

    auto* m = new (std::nothrow) NetqMonitor();
    if (!m) {
        netq__set_last_error("allocation failed");
        return nullptr;
    }

    m->config = *config;

    m->ema = netq_ema_create(config->estimator.decay_constant);
    m->hysteresis = netq_hysteresis_create(config->hysteresis.hysteresis_percent);
    m->classifier = netq_classifier_create(
        &config->thresholds,
        m->hysteresis,
        config->classifier.samples_to_confirm_change);

    if (!m->ema || !m->hysteresis || !m->classifier) {
        netq__set_last_error("failed to initialize components");
        delete m;
        return nullptr;
    }

    netq__set_last_error("");
    return m;
}

void netq_monitor_destroy(NetqMonitor* monitor) {
    delete monitor;
}

int netq_monitor_record(NetqMonitor* m, const NetqSample* sample) {
    if (!m || !sample) return 0;
    std::lock_guard<std::mutex> _lk(m->mu);

    if (!accept_sample(&m->config.sampling, sample)) return 0;

    double kbps = sample_to_kbps(sample->bytes, sample->duration_ms);

    // Reject absurdly low speeds
    if (!std::isfinite(kbps) || kbps <= 0.0 || kbps < m->config.sampling.min_bits_per_ms) return 0;

    m->observe_time(sample->at_ms);

    double avg = netq_ema_add_sample(m->ema, kbps);
    m->push_recent(avg);
    m->refresh_report(m->last_observed_ms, true);
    return 1;
}

void netq_monitor_hint_link_kbps(NetqMonitor* m, int kbps, int64_t at_ms) {
    if (!m || at_ms < 0) return;
    std::lock_guard<std::mutex> _lk(m->mu);
    m->observe_time(at_ms);
    m->link_hint_kbps = kbps > 0 ? kbps : 0;
    m->link_hint_at_ms = at_ms;
    m->refresh_report(m->last_observed_ms);
}

void netq_monitor_route_changed(NetqMonitor* m) {
    // netq_monitor_reset() is already synchronized.
    netq_monitor_reset(m);
}

void netq_monitor_reset(NetqMonitor* m) {
    netq_monitor_reset_at(m, current_time_ms());
}

void netq_monitor_reset_at(NetqMonitor* m, int64_t at_ms) {
    if (!m) return;
    std::lock_guard<std::mutex> _lk(m->mu);
    m->reset(at_ms >= 0 ? at_ms : current_time_ms());
}

NetqReport netq_monitor_current(const NetqMonitor* m) {
    if (!m) {
        NetqReport r = {};
        r.quality = NETQ_QUALITY_UNKNOWN;
        r.estimated_kbps = std::numeric_limits<double>::quiet_NaN();
        return r;
    }
    std::lock_guard<std::mutex> _lk(m->mu);
    return m->last_report;
}

} // extern "C"

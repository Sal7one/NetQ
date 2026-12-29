#include "netq/netq.h"

#include <cmath>
#include <new>
#include <algorithm>
#include <limits>
#include <climits>

struct NetqLogEma {
    double decay_constant;
    int    cutover;
    int    count;
    double log_avg;
    bool   has_value;

    explicit NetqLogEma(double dc)
        : decay_constant(dc)
        , cutover(static_cast<int>(std::min(static_cast<double>(INT_MAX), std::ceil(1.0 / dc))))
        , count(0)
        , log_avg(0.0)
        , has_value(false)
    {}
};

extern "C" {

NetqLogEma* netq_ema_create(double decay_constant) {
    if (!std::isfinite(decay_constant) || decay_constant <= 0.0 || decay_constant >= 1.0) return nullptr;
    return new (std::nothrow) NetqLogEma(decay_constant);
}

void netq_ema_destroy(NetqLogEma* ema) {
    delete ema;
}

double netq_ema_add_sample(NetqLogEma* ema, double sample_kbps) {
    if (!ema || !std::isfinite(sample_kbps) || sample_kbps <= 0.0) return std::numeric_limits<double>::quiet_NaN();

    double s = std::log(sample_kbps);

    if (!ema->has_value) {
        ema->log_avg = s;
        ema->has_value = true;
    } else {
        int n = ema->count;
        double alpha;
        if (n < ema->cutover) {
            // Cutover phase: higher weight for early samples → faster convergence
            alpha = 1.0 / (static_cast<double>(n) + 1.0);
        } else {
            alpha = ema->decay_constant;
        }
        ema->log_avg = (1.0 - alpha) * ema->log_avg + alpha * s;
    }

    if (ema->count < INT_MAX) ema->count++;
    return std::exp(ema->log_avg);
}

double netq_ema_current(const NetqLogEma* ema) {
    if (!ema || !ema->has_value) return std::numeric_limits<double>::quiet_NaN();
    return std::exp(ema->log_avg);
}

int netq_ema_samples_seen(const NetqLogEma* ema) {
    return ema ? ema->count : 0;
}

void netq_ema_reset(NetqLogEma* ema) {
    if (!ema) return;
    ema->count = 0;
    ema->log_avg = 0.0;
    ema->has_value = false;
}

} // extern "C"

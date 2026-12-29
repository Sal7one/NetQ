#include "netq_components.h"

#include <cmath>
#include <new>
#include <climits>

NetqLogEma::NetqLogEma(double dc)
    : decay_constant(dc)
    // Saturate before division: even a positive subnormal decay is valid.
    , cutover(dc <= 1.0 / INT_MAX ? INT_MAX : static_cast<int>(std::ceil(1.0 / dc)))
{}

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

    // Preserve exact constant rates at band boundaries instead of rounding through exp(log(x)).
    if (ema->count == 0) {
        ema->log_avg = std::log(sample_kbps);
        ema->estimate = sample_kbps;
    } else if (sample_kbps != ema->estimate) {
        int n = ema->count;
        double alpha;
        if (n < ema->cutover) {
            // Cutover phase: higher weight for early samples → faster convergence
            alpha = 1.0 / (static_cast<double>(n) + 1.0);
        } else {
            alpha = ema->decay_constant;
        }
        ema->log_avg = (1.0 - alpha) * ema->log_avg + alpha * std::log(sample_kbps);
        // Rounding a convex combination near log(DBL_MAX) can overflow exp.
        static const double max_log = std::log(std::numeric_limits<double>::max());
        if (ema->log_avg >= max_log) {
            ema->log_avg = max_log;
            ema->estimate = std::numeric_limits<double>::max();
        } else {
            ema->estimate = std::exp(ema->log_avg);
        }
    }

    if (ema->count < INT_MAX) ema->count++;
    return ema->estimate;
}

double netq_ema_current(const NetqLogEma* ema) {
    return ema ? ema->estimate : std::numeric_limits<double>::quiet_NaN();
}

int netq_ema_samples_seen(const NetqLogEma* ema) {
    return ema ? ema->count : 0;
}

void netq_ema_reset(NetqLogEma* ema) {
    if (!ema) return;
    ema->count = 0;
    ema->log_avg = 0.0;
    ema->estimate = std::numeric_limits<double>::quiet_NaN();
}

} // extern "C"

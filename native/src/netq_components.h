#pragma once

#include "netq/netq.h"
#include <limits>

// Private definitions of the opaque C handles. A monitor owns these inline;
// standalone callers still use the individual create/destroy functions.
struct NetqLogEma {
    const double decay_constant;
    const int cutover;
    int count = 0;
    double log_avg = 0.0;
    double estimate = std::numeric_limits<double>::quiet_NaN();

    explicit NetqLogEma(double dc);
};

struct NetqHysteresis {
    const double top_multiplier;
    const double bottom_multiplier;

    explicit NetqHysteresis(double percent)
        : top_multiplier(100.0 / (100.0 - percent))
        , bottom_multiplier((100.0 - percent) / 100.0)
    {}
};

struct NetqClassifier {
    const NetqThresholds thresholds;
    const NetqHysteresis* const hysteresis;  // borrowed for the classifier's lifetime
    const int samples_to_confirm;
    NetqConnectionQuality current = NETQ_QUALITY_UNKNOWN;
    NetqConnectionQuality pending = NETQ_QUALITY_UNKNOWN;
    int pending_count = 0;

    NetqClassifier(const NetqThresholds& t, const NetqHysteresis& h, int stc)
        : thresholds(t), hysteresis(&h), samples_to_confirm(stc)
    {}
};

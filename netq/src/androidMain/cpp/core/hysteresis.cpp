#include "netq/netq.h"
#include <new>
#include <cmath>

struct NetqHysteresis {
    double hysteresis_percent;
    double top_multiplier;
    double bottom_multiplier;

    explicit NetqHysteresis(double hp)
        : hysteresis_percent(hp)
        , top_multiplier(100.0 / (100.0 - hp))
        , bottom_multiplier((100.0 - hp) / 100.0)
    {}
};

extern "C" {

NetqHysteresis* netq_hysteresis_create(double hysteresis_percent) {
    if (!std::isfinite(hysteresis_percent) || hysteresis_percent < 0.0 || hysteresis_percent >= 99.0) return nullptr;
    return new (std::nothrow) NetqHysteresis(hysteresis_percent);
}

void netq_hysteresis_destroy(NetqHysteresis* h) {
    delete h;
}

double netq_hysteresis_top_multiplier(const NetqHysteresis* h) {
    return h ? h->top_multiplier : 1.0;
}

double netq_hysteresis_bottom_multiplier(const NetqHysteresis* h) {
    return h ? h->bottom_multiplier : 1.0;
}

int netq_hysteresis_allows_upgrade(const NetqHysteresis* h,
                                   double estimate_kbps,
                                   double boundary_kbps) {
    if (!h) return 1;
    return estimate_kbps >= boundary_kbps * h->top_multiplier ? 1 : 0;
}

int netq_hysteresis_allows_downgrade(const NetqHysteresis* h,
                                     double estimate_kbps,
                                     double boundary_kbps) {
    if (!h) return 1;
    return estimate_kbps <= boundary_kbps * h->bottom_multiplier ? 1 : 0;
}

} // extern "C"

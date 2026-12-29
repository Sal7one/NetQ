#include "netq/netq.h"

#include <cmath>
#include <new>

struct NetqClassifier {
    NetqThresholds        thresholds;
    NetqHysteresis*       hysteresis;   // non-owning; caller manages lifetime
    int                   samples_to_confirm;

    NetqConnectionQuality current;
    NetqConnectionQuality pending;
    int                   pending_count;

    NetqClassifier(const NetqThresholds* t, NetqHysteresis* h, int stc)
        : thresholds(*t)
        , hysteresis(h)
        , samples_to_confirm(stc)
        , current(NETQ_QUALITY_UNKNOWN)
        , pending(NETQ_QUALITY_UNKNOWN)
        , pending_count(0)
    {}
};

/* ── helpers (internal) ────────────────────────────────────────── */

static int rank(NetqConnectionQuality q) {
    switch (q) {
        case NETQ_QUALITY_UNKNOWN:   return 0;
        case NETQ_QUALITY_POOR:      return 1;
        case NETQ_QUALITY_MODERATE:  return 2;
        case NETQ_QUALITY_GOOD:      return 3;
        case NETQ_QUALITY_EXCELLENT: return 4;
    }
    return 0;
}

static NetqConnectionQuality bucket_for(const NetqThresholds* t, double kbps) {
    if (kbps < t->poor_max_kbps)     return NETQ_QUALITY_POOR;
    if (kbps < t->moderate_max_kbps) return NETQ_QUALITY_MODERATE;
    if (kbps < t->good_max_kbps)     return NETQ_QUALITY_GOOD;
    return NETQ_QUALITY_EXCELLENT;
}

/**
 * Returns the boundary (kbps) between two adjacent quality levels,
 * or -1 if they are not adjacent.
 */
static double boundary_between(const NetqThresholds* t,
                               NetqConnectionQuality a,
                               NetqConnectionQuality b) {
    // Normalize so lo < hi
    int ra = rank(a), rb = rank(b);
    if (ra > rb) { auto tmp = ra; ra = rb; rb = tmp; }

    // Adjacent pairs
    if (ra == 1 && rb == 2) return static_cast<double>(t->poor_max_kbps);
    if (ra == 2 && rb == 3) return static_cast<double>(t->moderate_max_kbps);
    if (ra == 3 && rb == 4) return static_cast<double>(t->good_max_kbps);

    // Non-adjacent: require crossing the *final* boundary for the target band.
// This avoids allowing POOR→GOOD based only on the POOR|MODERATE boundary.
if (ra == 1 && rb == 3) return static_cast<double>(t->moderate_max_kbps); // target GOOD
if (ra == 1 && rb == 4) return static_cast<double>(t->good_max_kbps);     // target EXCELLENT
if (ra == 2 && rb == 4) return static_cast<double>(t->good_max_kbps);     // target EXCELLENT

return -1.0;
}

static int hysteresis_allows(const NetqClassifier* c,
                             NetqConnectionQuality current_q,
                             NetqConnectionQuality target_q,
                             double estimate_kbps) {
    if (current_q == target_q) return 1;

    double bnd = boundary_between(&c->thresholds, current_q, target_q);
    if (bnd < 0.0) return 1; // unknown transition, allow

    int upgrading = rank(target_q) > rank(current_q);
    if (upgrading) {
        return netq_hysteresis_allows_upgrade(c->hysteresis, estimate_kbps, bnd);
    } else {
        return netq_hysteresis_allows_downgrade(c->hysteresis, estimate_kbps, bnd);
    }
}

extern "C" {

NetqClassifier* netq_classifier_create(const NetqThresholds* thresholds,
                                       NetqHysteresis* hysteresis,
                                       int samples_to_confirm) {
    if (!thresholds || !hysteresis || samples_to_confirm < 1) return nullptr;
    return new (std::nothrow) NetqClassifier(thresholds, hysteresis, samples_to_confirm);
}

void netq_classifier_destroy(NetqClassifier* c) {
    delete c;
}

NetqConnectionQuality netq_classifier_classify(NetqClassifier* c,
                                               double estimate_kbps,
                                               int has_estimate,
                                               int min_samples_met) {
    if (!c) return NETQ_QUALITY_UNKNOWN;

    if (!has_estimate || !min_samples_met) return NETQ_QUALITY_UNKNOWN;

    NetqConnectionQuality target = bucket_for(&c->thresholds, estimate_kbps);

    // First real classification from UNKNOWN → instant
    if (c->current == NETQ_QUALITY_UNKNOWN) {
        c->current = target;
        c->pending = NETQ_QUALITY_UNKNOWN;
        c->pending_count = 0;
        return c->current;
    }

    // Check hysteresis
    if (!hysteresis_allows(c, c->current, target, estimate_kbps)) {
        c->pending = NETQ_QUALITY_UNKNOWN;
        c->pending_count = 0;
        return c->current;
    }

    // Same bucket → nothing to do
    if (target == c->current) {
        c->pending = NETQ_QUALITY_UNKNOWN;
        c->pending_count = 0;
        return c->current;
    }

    // N-sample confirmation gate
    if (c->pending != target) {
        c->pending = target;
        c->pending_count = 1;
        return c->current;
    }

    c->pending_count++;
    if (c->pending_count >= c->samples_to_confirm) {
        c->current = target;
        c->pending = NETQ_QUALITY_UNKNOWN;
        c->pending_count = 0;
    }

    return c->current;
}

NetqConnectionQuality netq_classifier_current(const NetqClassifier* c) {
    return c ? c->current : NETQ_QUALITY_UNKNOWN;
}

void netq_classifier_reset(NetqClassifier* c) {
    if (!c) return;
    c->current = NETQ_QUALITY_UNKNOWN;
    c->pending = NETQ_QUALITY_UNKNOWN;
    c->pending_count = 0;
}

} // extern "C"

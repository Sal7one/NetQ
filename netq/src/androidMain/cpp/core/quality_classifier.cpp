#include "netq/netq.h"

#include <cmath>
#include <new>
#include <climits>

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

// Cross the entry boundary of the target band, in the direction of travel.
static double boundary_for(const NetqThresholds* t, NetqConnectionQuality target, bool upgrading) {
    const int boundary = upgrading ? rank(target) - 1 : rank(target);
    switch (boundary) {
        case 1: return t->poor_max_kbps;
        case 2: return t->moderate_max_kbps;
        case 3: return t->good_max_kbps;
        default: return -1.0;
    }
}

static int hysteresis_allows(const NetqClassifier* c,
                             NetqConnectionQuality current_q,
                             NetqConnectionQuality target_q,
                             double estimate_kbps) {
    if (current_q == target_q) return 1;

    int upgrading = rank(target_q) > rank(current_q);
    double bnd = boundary_for(&c->thresholds, target_q, upgrading != 0);
    if (bnd < 0.0) return 1; // unknown transition, allow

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
    if (!thresholds || !hysteresis || samples_to_confirm < 1 ||
        thresholds->poor_max_kbps <= 0 ||
        thresholds->poor_max_kbps >= thresholds->moderate_max_kbps ||
        thresholds->moderate_max_kbps >= thresholds->good_max_kbps) return nullptr;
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

    if (!has_estimate || !min_samples_met || !std::isfinite(estimate_kbps) || estimate_kbps <= 0.0)
        return NETQ_QUALITY_UNKNOWN;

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
    } else if (c->pending_count < INT_MAX) {
        c->pending_count++;
    }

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

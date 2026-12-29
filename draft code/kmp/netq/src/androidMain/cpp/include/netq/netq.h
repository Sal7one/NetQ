#ifndef NETQ_H
#define NETQ_H

#include "netq_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ── Defaults ──────────────────────────────────────────────────── */
/* ── Errors ──────────────────────────────────────────────────── */

/**
 * Returns a thread-local error message for the last failure in this library.
 * The returned pointer remains valid until the next call that updates the error.
 */
const char* netq_last_error(void);


/**
 * Returns a NetqConfig populated with sensible defaults.
 * Use this as a starting point, then override fields as needed.
 */
NetqConfig netq_config_defaults(void);

/* ── Monitor (main entry point) ────────────────────────────────── */

typedef struct NetqMonitor NetqMonitor;

NetqMonitor* netq_monitor_create(const NetqConfig* config);
void         netq_monitor_destroy(NetqMonitor* monitor);

/**
 * Record a throughput sample.
 * Returns 1 if accepted, 0 if rejected (noise/too small/etc).
 */
int  netq_monitor_record(NetqMonitor* monitor, const NetqSample* sample);

/**
 * Provide a link-layer downstream hint (e.g. from ConnectivityManager).
 * kbps <= 0 clears the hint.
 */
void netq_monitor_hint_link_kbps(NetqMonitor* monitor, int kbps, int64_t at_ms);

/**
 * Signal that the default network route changed (wifi<->cell, etc).
 * This resets internal state.
 */
void netq_monitor_route_changed(NetqMonitor* monitor);

/**
 * Full reset of all internal state.
 */
void netq_monitor_reset(NetqMonitor* monitor);

/**
 * Get the current quality report.
 * estimated_kbps is NaN when quality == NETQ_QUALITY_UNKNOWN.
 */
NetqReport netq_monitor_current(const NetqMonitor* monitor);

/* ── Individual components (for unit testing / advanced use) ───── */

typedef struct NetqLogEma NetqLogEma;

NetqLogEma* netq_ema_create(double decay_constant);
void        netq_ema_destroy(NetqLogEma* ema);
double      netq_ema_add_sample(NetqLogEma* ema, double sample_kbps);
double      netq_ema_current(const NetqLogEma* ema); /* NaN if empty */
int         netq_ema_samples_seen(const NetqLogEma* ema);
void        netq_ema_reset(NetqLogEma* ema);

typedef struct NetqHysteresis NetqHysteresis;

NetqHysteresis* netq_hysteresis_create(double hysteresis_percent);
void            netq_hysteresis_destroy(NetqHysteresis* h);
double          netq_hysteresis_top_multiplier(const NetqHysteresis* h);
double          netq_hysteresis_bottom_multiplier(const NetqHysteresis* h);
int             netq_hysteresis_allows_upgrade(const NetqHysteresis* h,
                                               double estimate_kbps,
                                               double boundary_kbps);
int             netq_hysteresis_allows_downgrade(const NetqHysteresis* h,
                                                 double estimate_kbps,
                                                 double boundary_kbps);

typedef struct NetqClassifier NetqClassifier;

NetqClassifier* netq_classifier_create(const NetqThresholds* thresholds,
                                       NetqHysteresis* hysteresis,
                                       int samples_to_confirm);
void                  netq_classifier_destroy(NetqClassifier* c);
NetqConnectionQuality netq_classifier_classify(NetqClassifier* c,
                                               double estimate_kbps,
                                               int has_estimate,
                                               int min_samples_met);
NetqConnectionQuality netq_classifier_current(const NetqClassifier* c);
void                  netq_classifier_reset(NetqClassifier* c);

#ifdef __cplusplus
}
#endif

#endif /* NETQ_H */

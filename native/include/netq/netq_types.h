#ifndef NETQ_TYPES_H
#define NETQ_TYPES_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ── Enums ─────────────────────────────────────────────────────── */

typedef enum {
    NETQ_QUALITY_UNKNOWN   = 0,
    NETQ_QUALITY_POOR      = 1,
    NETQ_QUALITY_MODERATE  = 2,
    NETQ_QUALITY_GOOD      = 3,
    NETQ_QUALITY_EXCELLENT = 4
} NetqConnectionQuality;

/* ── Config structs ────────────────────────────────────────────── */

typedef struct {
    int poor_max_kbps;     /* default 150  */
    int moderate_max_kbps; /* default 550  */
    int good_max_kbps;     /* default 2000 */
} NetqThresholds;

typedef struct {
    int64_t min_bytes_per_sample; /* default 8000  */
    int64_t min_duration_ms;     /* default 50    */
    int64_t max_duration_ms;     /* default 30000 */
    double  min_bits_per_ms;     /* default 10.0  */
} NetqSamplingConfig;

typedef struct {
    double decay_constant;  /* (0,1), default 0.05 */
} NetqEstimatorConfig;

typedef struct {
    double hysteresis_percent; /* [0,99), default 20.0 */
} NetqHysteresisConfig;

typedef struct {
    int samples_to_confirm_change; /* >= 1, default 5 */
} NetqClassifierConfig;

typedef struct {
    NetqThresholds        thresholds;
    NetqSamplingConfig    sampling;
    NetqEstimatorConfig   estimator;
    NetqHysteresisConfig  hysteresis;
    NetqClassifierConfig  classifier;
} NetqConfig;

/* ── Sample input ──────────────────────────────────────────────── */

typedef struct {
    int64_t bytes;
    int64_t duration_ms;
    int64_t at_ms;
} NetqSample;

/* ── Report output ─────────────────────────────────────────────── */

typedef struct {
    NetqConnectionQuality quality;
    double  estimated_kbps;   /* NaN until the first accepted sample */
    double  confidence;       /* 0..1            */
    double  stability;        /* 0..1            */
    int     sample_count;
    int64_t last_updated_ms;
} NetqReport;

#ifdef __cplusplus
}
#endif

#endif /* NETQ_TYPES_H */

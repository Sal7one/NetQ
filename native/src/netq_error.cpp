#include "netq/netq.h"

// All diagnostics are string literals. Reporting allocation failure must not allocate.
static thread_local const char* g_last_error = "";

extern "C" {

const char* netq_last_error(void) {
    return g_last_error;
}

} // extern "C"

// Internal helper (not in public header)
void netq__set_last_error(const char* msg) {
    g_last_error = (msg ? msg : "");
}

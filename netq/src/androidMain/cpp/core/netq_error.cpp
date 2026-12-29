#include "netq/netq.h"
#include <string>

static thread_local std::string g_last_error;

extern "C" {

const char* netq_last_error(void) {
    return g_last_error.empty() ? "" : g_last_error.c_str();
}

} // extern "C"

// Internal helper (not in public header)
void netq__set_last_error(const char* msg) {
    g_last_error = (msg ? msg : "");
}

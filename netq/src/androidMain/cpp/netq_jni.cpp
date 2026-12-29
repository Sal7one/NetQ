#include <jni.h>
#include <atomic>
#include <new>
#include "netq/netq.h"

namespace {

void throwJava(JNIEnv* env, const char* type, const char* message) {
    if (env->ExceptionCheck()) return;
    if (jclass error = env->FindClass(type)) env->ThrowNew(error, message);
}

// Neither a native allocation failure nor a C++ lock exception may unwind through JNI.
template <typename F>
auto guarded(JNIEnv* env, F call) noexcept -> decltype(call()) {
    try {
        return call();
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/OutOfMemoryError", "NetQ native allocation failed");
    } catch (...) {
        throwJava(env, "java/lang/IllegalStateException", "NetQ native operation failed");
    }
    return decltype(call())();
}

jmethodID reportFactory(JNIEnv* env, jobject receiver) {
    // The final receiver keeps its declaring class alive during each call. The library
    // belongs to that class loader; do not pin the loader with a global jclass.
    static std::atomic<jmethodID> cached{nullptr};
    if (auto method = cached.load(std::memory_order_acquire)) return method;
    jclass cls = env->GetObjectClass(receiver);
    if (!cls) return nullptr;
    jmethodID method = env->GetMethodID(cls, "makeReport", "(IDDDIJ)Lcom/yourorg/netq/QualityReport;");
    env->DeleteLocalRef(cls);
    if (method) cached.store(method, std::memory_order_release);
    return method;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeCreate(JNIEnv* env, jobject) {
    return guarded(env, [] {
        const NetqConfig cfg = netq_config_defaults();
        return reinterpret_cast<jlong>(netq_monitor_create(&cfg));
    });
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeCreateConfigured(JNIEnv* env, jobject,
        jint poor, jint moderate, jint good, jlong minBytes, jlong minDuration, jlong maxDuration,
        jdouble minKbps, jdouble decay, jdouble hysteresis, jint confirm) {
    return guarded(env, [&] {
        NetqConfig cfg = netq_config_defaults();
        cfg.thresholds = {poor, moderate, good};
        cfg.sampling = {minBytes, minDuration, maxDuration, minKbps};
        cfg.estimator.decay_constant = decay;
        cfg.hysteresis.hysteresis_percent = hysteresis;
        cfg.classifier.samples_to_confirm_change = confirm;
        return reinterpret_cast<jlong>(netq_monitor_create(&cfg));
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    netq_monitor_destroy(reinterpret_cast<NetqMonitor*>(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeRecord(JNIEnv* env, jobject, jlong handle,
                                                               jlong bytes, jlong durationMs, jlong atMs) {
    return guarded(env, [&] {
        const NetqSample sample{bytes, durationMs, atMs};
        return netq_monitor_record(reinterpret_cast<NetqMonitor*>(handle), &sample) ? JNI_TRUE : JNI_FALSE;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeHintLinkKbps(JNIEnv* env, jobject, jlong handle,
                                                                     jint kbps, jlong atMs) {
    guarded(env, [&] { netq_monitor_hint_link_kbps(reinterpret_cast<NetqMonitor*>(handle), kbps, atMs); });
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeRouteChanged(JNIEnv* env, jobject, jlong handle) {
    guarded(env, [&] { netq_monitor_route_changed(reinterpret_cast<NetqMonitor*>(handle)); });
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeReset(JNIEnv* env, jobject, jlong handle, jlong atMs) {
    guarded(env, [&] { netq_monitor_reset_at(reinterpret_cast<NetqMonitor*>(handle), atMs); });
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeCurrent(JNIEnv* env, jobject receiver, jlong handle) {
    return guarded(env, [&]() -> jobject {
        const jmethodID factory = reportFactory(env, receiver);
        if (!factory) return nullptr;
        const NetqReport r = netq_monitor_current(reinterpret_cast<NetqMonitor*>(handle));
        jobject report = env->CallObjectMethod(receiver, factory, static_cast<jint>(r.quality),
            r.estimated_kbps, r.confidence, r.stability, static_cast<jint>(r.sample_count),
            static_cast<jlong>(r.last_updated_ms));
        return env->ExceptionCheck() ? nullptr : report;
    });
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeLastError(JNIEnv* env, jobject) {
    return guarded(env, [&] {
        const char* msg = netq_last_error();
        return env->NewStringUTF(msg ? msg : "");
    });
}

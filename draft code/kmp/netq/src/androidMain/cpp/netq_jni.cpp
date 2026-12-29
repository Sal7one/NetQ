#include <jni.h>
#include <string>
#include <cmath>
#include "netq/netq.h"

static jobject getQualityEnum(JNIEnv* env, int q) {
    jclass cls = env->FindClass("com/yourorg/netq/ConnectionQuality");
    jmethodID valuesMid = env->GetStaticMethodID(cls, "values", "()[Lcom/yourorg/netq/ConnectionQuality;");
    jobjectArray arr = (jobjectArray)env->CallStaticObjectMethod(cls, valuesMid);

    int idx = 0; // UNKNOWN
    switch (q) {
        case NETQ_QUALITY_POOR: idx = 1; break;
        case NETQ_QUALITY_MODERATE: idx = 2; break;
        case NETQ_QUALITY_GOOD: idx = 3; break;
        case NETQ_QUALITY_EXCELLENT: idx = 4; break;
        default: idx = 0; break;
    }
    jobject v = env->GetObjectArrayElement(arr, idx);
    env->DeleteLocalRef(arr);
    return v;
}

extern "C"
JNIEXPORT jlong JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    NetqConfig cfg = netq_config_defaults();
    NetqMonitor* m = netq_monitor_create(&cfg);
    return reinterpret_cast<jlong>(m);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    netq_monitor_destroy(m);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeRecord(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle,
                                                               jlong bytes, jlong durationMs, jlong atMs) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    if (!m) return JNI_FALSE;
    NetqSample s;
    s.bytes = (int64_t)bytes;
    s.duration_ms = (int64_t)durationMs;
    s.at_ms = (int64_t)atMs;
    int ok = netq_monitor_record(m, &s);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeHintLinkKbps(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle,
                                                                     jint kbps, jlong atMs) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    if (!m) return;
    netq_monitor_hint_link_kbps(m, (int)kbps, (int64_t)atMs);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeRouteChanged(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    if (!m) return;
    netq_monitor_route_changed(m);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeReset(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    if (!m) return;
    netq_monitor_reset(m);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeCurrent(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* m = reinterpret_cast<NetqMonitor*>(handle);
    NetqReport r = netq_monitor_current(m);

    jclass reportCls = env->FindClass("com/yourorg/netq/QualityReport");
    jclass doubleCls = env->FindClass("java/lang/Double");

    jobject qEnum = getQualityEnum(env, r.quality);

    jobject estObj = nullptr;
    if (!std::isnan(r.estimated_kbps)) {
        jmethodID doubleCtor = env->GetMethodID(doubleCls, "<init>", "(D)V");
        estObj = env->NewObject(doubleCls, doubleCtor, (jdouble)r.estimated_kbps);
    }

    jmethodID ctor = env->GetMethodID(
        reportCls,
        "<init>",
        "(Lcom/yourorg/netq/ConnectionQuality;Ljava/lang/Double;DDIJ)V"
    );

    jobject obj = env->NewObject(
        reportCls,
        ctor,
        qEnum,
        estObj,
        (jdouble)r.confidence,
        (jdouble)r.stability,
        (jint)r.sample_count,
        (jlong)r.last_updated_ms
    );

    if (estObj) env->DeleteLocalRef(estObj);
    env->DeleteLocalRef(qEnum);
    return obj;
}

extern "C"
JNIEXPORT jstring JNICALL
Java_com_yourorg_netq_NativeNetworkQualityMonitor_nativeLastError(JNIEnv* env, jobject /*thiz*/) {
    const char* msg = netq_last_error();
    return env->NewStringUTF(msg ? msg : "");
}

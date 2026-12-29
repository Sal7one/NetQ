#include <jni.h>
#include <new>
#include "netq/device_traffic_sampler.h"

namespace {

template <typename T>
T globalRef(JNIEnv* env, T local) {
  if (!local) return nullptr;
  auto global = static_cast<T>(env->NewGlobalRef(local));
  env->DeleteLocalRef(local);
  return global;
}

// Resolve Android APIs only for opted-in samplers. The owner serializes read/reset/close;
// global references, unlike JNIEnv and local references, can follow it across threads.
struct TrafficHandle {
  explicit TrafficHandle(jlong maxGap) : sampler(maxGap) {}

  netq::DeviceTrafficSampler sampler;
  jclass stats = nullptr;
  jclass clock = nullptr;
  jmethodID totalRx = nullptr, totalTx = nullptr, uidRx = nullptr, uidTx = nullptr;
  jmethodID elapsed = nullptr;
  jlongArray window = nullptr;

  bool bind(JNIEnv* env) {
    stats = globalRef(env, env->FindClass("android/net/TrafficStats"));
    if (!stats) return false;
    totalRx = env->GetStaticMethodID(stats, "getTotalRxBytes", "()J");
    if (!totalRx) return false;
    totalTx = env->GetStaticMethodID(stats, "getTotalTxBytes", "()J");
    if (!totalTx) return false;
    uidRx = env->GetStaticMethodID(stats, "getUidRxBytes", "(I)J");
    if (!uidRx) return false;
    uidTx = env->GetStaticMethodID(stats, "getUidTxBytes", "(I)J");
    if (!uidTx) return false;
    clock = globalRef(env, env->FindClass("android/os/SystemClock"));
    if (!clock) return false;
    elapsed = env->GetStaticMethodID(clock, "elapsedRealtime", "()J");
    if (!elapsed) return false;
    window = globalRef(env, env->NewLongArray(5));
    return window != nullptr;
  }

  void release(JNIEnv* env) {
    if (window) env->DeleteGlobalRef(window);
    if (clock) env->DeleteGlobalRef(clock);
    if (stats) env->DeleteGlobalRef(stats);
  }

  bool read(JNIEnv* env, jint uid) {
    const jlong rx = uid < 0 ? env->CallStaticLongMethod(stats, totalRx)
                             : env->CallStaticLongMethod(stats, uidRx, uid);
    if (env->ExceptionCheck()) return false;
    const jlong tx = uid < 0 ? env->CallStaticLongMethod(stats, totalTx)
                             : env->CallStaticLongMethod(stats, uidTx, uid);
    if (env->ExceptionCheck()) return false;
    const jlong at = env->CallStaticLongMethod(clock, elapsed);
    if (env->ExceptionCheck()) return false;

    const auto result = sampler.update(rx, tx, at);
    const jlong values[] = {static_cast<jlong>(result.status), result.at_ms,
                            result.duration_ms, result.rx_bytes, result.tx_bytes};
    env->SetLongArrayRegion(window, 0, 5, values);
    return !env->ExceptionCheck();
  }
};

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_yourorg_netq_device_NativeTrafficCounters_nativeCreate(JNIEnv* env, jobject, jlong maxGap) {
  auto* handle = new (std::nothrow) TrafficHandle(maxGap);
  if (!handle) {
    jclass error = env->FindClass("java/lang/OutOfMemoryError");
    if (error) env->ThrowNew(error, "Cannot allocate NetQ traffic sampler");
    return 0;
  }
  if (!handle->bind(env)) {
    handle->release(env);
    delete handle;
    return 0;
  }
  return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_device_NativeTrafficCounters_nativeDestroy(JNIEnv* env, jobject, jlong handle) {
  auto* traffic = reinterpret_cast<TrafficHandle*>(handle);
  if (!traffic) return;
  traffic->release(env);
  delete traffic;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yourorg_netq_device_NativeTrafficCounters_nativeReset(JNIEnv*, jobject, jlong handle) {
  if (auto* traffic = reinterpret_cast<TrafficHandle*>(handle)) traffic->sampler.reset();
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_yourorg_netq_device_NativeTrafficCounters_nativeRead(JNIEnv* env, jobject, jlong handle, jint uid) {
  auto* traffic = reinterpret_cast<TrafficHandle*>(handle);
  if (!traffic) return nullptr;
  if (!traffic->read(env, uid)) {
    // Propagate the original Java exception. Never span a failed read with the next delta.
    traffic->sampler.reset();
    return nullptr;
  }
  return traffic->window;
}

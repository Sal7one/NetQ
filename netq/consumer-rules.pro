# Exported Java_* entry points and the single callback resolved by GetMethodID.
# Keep QualityReport's descriptor, not its members or the Kotlin-only enum.
-keep,includedescriptorclasses class com.yourorg.netq.NativeNetworkQualityMonitor {
    native <methods>;
    private com.yourorg.netq.QualityReport makeReport(int,double,double,double,int,long);
}
-keep class com.yourorg.netq.device.NativeTrafficCounters {
    native <methods>;
}

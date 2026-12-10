package com.tencent.mars.xlog;

/** Required Xlog JNI surface. Suzu does not open a native log appender or upload logs. */
public final class LogLogic {
    public static native int getAppenderModeFromCfg();
    public static native int getIPxxLogLevel();
    public static native int getLogLevelFromCfg();
    public static native void initIPxxLogInfo();
    public static native void setIPxxLogML(int mode, int level);
    public static long getDalvikHeap() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / 1024;
    }
    public static long getNativeHeap() { return android.os.Debug.getNativeHeapAllocatedSize() / 1024; }
    public static String getVmStatus() {
        try {
            return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/status")),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException error) { return ""; }
    }
    public static String getVmSize() {
        for (String line : getVmStatus().split("\n")) if (line.startsWith("VmSize")) return line;
        return "";
    }
    public static String appendMemLog(String text) { return text; }
    public static void hitLogRuleCallback(String a, String b, String c, int d, String e) {
        // Native logging/rule upload is not enabled by this experiment.
    }
}

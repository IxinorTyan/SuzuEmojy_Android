package com.tencent.mars.xlog;

/** Initialization-only native diagnostics, opt-in for a locally connected test device. */
public final class Xlog {
    public static final class XLogConfig {
        public String cachedir;
        public String logdir;
        public String nameprefix = "suzu-token-init";
        public int level = 2;
        public int mode = 1;
        public String pubkey = "";
        public int compressmode = 0;
        public int compresslevel = 6;
        public int cachedays = 0;
    }
    private static native void appenderOpen(XLogConfig config);
    public native void appenderClose();
    public native void setConsoleLogOpen(long instance, boolean enabled);
    public native void setLogLevel(long instance, int level);

    public void openForInitialization(java.io.File cache) {
        java.io.File directory = new java.io.File(cache, "native-token-init-diagnostics");
        directory.mkdirs();
        XLogConfig config = new XLogConfig();
        config.cachedir = directory.getAbsolutePath();
        config.logdir = directory.getAbsolutePath();
        appenderOpen(config);
        setLogLevel(0, 2);
        setConsoleLogOpen(0, true);
    }

    public void closeAfterInitialization() {
        setConsoleLogOpen(0, false);
        setLogLevel(0, 6);
        appenderClose();
    }
}

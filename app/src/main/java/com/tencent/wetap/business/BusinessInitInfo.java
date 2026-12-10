package com.tencent.wetap.business;

/** JNI layout for the user-supplied WeType 4.0.2 native runtime. */
public final class BusinessInitInfo {
    public BusinessBaseMsg platformBaseMsg;
    public int scene;
    public String uin;
    public String uniqueId;
    public String workDir;
    public int logLevel = 4;
    public boolean useDebugNet = false;
    public boolean needGetUin;
}

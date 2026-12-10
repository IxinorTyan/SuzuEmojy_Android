package com.tencent.wetap.business;

public final class BusinessTaskOption {
    public int timeoutMs = 15000;
    public int retryTimes = 0;
    public boolean enableSocketCb = false;
    public int networkType = 0;
    public boolean needNetworkExtraJson = false;
}

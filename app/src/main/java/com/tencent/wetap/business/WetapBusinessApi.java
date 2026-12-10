package com.tencent.wetap.business;

/** JNI signatures only. No official UIN, account state, certificate, or token is bundled. */
public final class WetapBusinessApi {
    private static final WetapBusinessApi INSTANCE = new WetapBusinessApi();
    private volatile NetworkTaskListener mNetworkTaskListener;

    public interface NetworkTaskListener {
        void onGetServerTimeStampEnd(long timestamp);
        void onInitEnd(int error, boolean changedUin, long uin);
        void onReceiveNotify(int type, byte[] body);
        void onReportDBBrokenCheckTriggered();
        SocketReadyResult onSocketReady(int fd, String url);
        void onSwitchServerEnd(boolean success);
        void onTaskEnd(int id, int error, byte[] response, byte[] report, String header, String extra);
        void onUploadLogCallBack();
        void onWsConnectionStatusUpdate(boolean connected);
    }

    static {
        for (String library : new String[] { "c++_shared", "wechatxlog", "cryptopp", "owl", "protobuf-lite",
                "andromeda", "ime_net", "wetap_business", "wetap_business_jni", "wcwss" }) {
            System.loadLibrary(library);
        }
    }

    public static WetapBusinessApi getInstance() { return INSTANCE; }
    public void setNetworkTaskListener(NetworkTaskListener listener) { mNetworkTaskListener = listener; }

    public static native void add_host_map_with_scope(String host, String ip, int port, int scope);
    public static native void finalize1();
    public static native String generate_device_code_v2(String ownInstallationInfo);
    public static native long get_commit_time();
    public static native String get_version();
    public static native int handwriting_seg_add_stroke(android.util.Pair[] points);
    public static native void handwriting_seg_create(int width, int height);
    public static native void handwriting_seg_flush();
    public static native void initialize(BusinessInitInfo info);
    public static native void net_cancel_task(int taskId);
    public static native void net_get_server_timestamp();
    public static native boolean net_handshake_if_needed();
    public static native void net_mark_db_broken();
    public static native void net_report_flush_to_db();
    public static native void net_reset_uin(String ownUin);
    public static native void net_set_socket_ready_callback(boolean enabled);
    public static native void net_start_auto_report_cache();
    public static native boolean net_start_receive_notify();
    public static native int net_start_task(int command, int subtype, byte[] body);
    public static native int net_start_task(int command, int subtype, byte[] body, BusinessTaskOption options);
    public static native void net_stop_auto_report_cache();
    public static native boolean net_stop_receive_notify();
    public static native void net_switch_server(boolean debugServer);
    public static native boolean net_update_process_status(int status);
    public static native boolean net_update_screen_status(int status);
    public static native void report_batch(String[] records);
    public static native void report_instant(String key, String value);
    public static native void report_single(String key, String value);

    private static void onGetSvrTimeStampEnd(long timestamp) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onGetServerTimeStampEnd(timestamp);
    }
    private static void onInitEvent(int error, boolean changed, long uin) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onInitEnd(error, changed, uin);
    }
    private static void onReceiveNotify(int type, byte[] body) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onReceiveNotify(type, body);
    }
    private static void onReportDBBrokenCheckTriggered() {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onReportDBBrokenCheckTriggered();
    }
    private static SocketReadyResult onSocketReady(int fd, String url) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        return listener == null ? new SocketReadyResult("", 0) : listener.onSocketReady(fd, url);
    }
    private static void onSwitchSvrEnd(boolean success) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onSwitchServerEnd(success);
    }
    private static void onTaskEvent(int id, int error, byte[] body, byte[] report, String header, String extra) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onTaskEnd(id, error, body, report, header, extra);
    }
    private static void onUploadLogCallBack() {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onUploadLogCallBack();
    }
    private static void onWsConnectionStatusUpdate(boolean connected) {
        NetworkTaskListener listener = INSTANCE.mNetworkTaskListener;
        if (listener != null) listener.onWsConnectionStatusUpdate(connected);
    }
}

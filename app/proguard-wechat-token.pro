# Proprietary native code looks up these fields, constructors and callback methods by name.
# Keep only the small handwritten JNI bridge, not all Tencent or Suzu code.
-keep class com.tencent.wetap.business.** { *; }
-keep class com.tencent.mars.xlog.Xlog { *; }
-keep class com.tencent.mars.xlog.Xlog$XLogConfig { *; }
-keep class com.tencent.mars.xlog.LogLogic { *; }

# Bound by an explicit class-name string in the keyboard process.
-keepnames class com.suzu.test.ime.sender.wxauth.WeChatTokenService

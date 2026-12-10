package com.suzu.test.ime.sender

/** Native transport uses four numeric components; the visible APK label may carry a suffix. */
internal object WeChatNativeClientVersion {
    fun wireVersion(versionName: String, versionCode: Int): String =
        "${versionName.substringBefore('-')}.$versionCode"
}

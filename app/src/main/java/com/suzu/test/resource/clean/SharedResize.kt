package com.suzu.test.resource.clean

import androidx.annotation.Keep

/** Same decoder, integer resampler and encoder as Windows native/resize. */
@Keep
internal object SharedResize {
    init { System.loadLibrary("suzu_resize") }

    external fun resize(bytes: ByteArray?, path: String?, limit: Int, animated: Boolean): ByteArray?
}

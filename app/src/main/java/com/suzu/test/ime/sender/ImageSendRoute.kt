package com.suzu.test.ime.sender

/** Normal keyboard sends: WeChat token protocol, QQ/TIM Sogou protocol, otherwise paste. */
internal object ImageSendRoute {
    enum class Route { WECHAT, SOGOU, PASTE }

    fun forPackage(packageName: String): Route = when (packageName) {
        "com.tencent.mm" -> Route.WECHAT
        "com.tencent.mobileqq", "com.tencent.tim" -> Route.SOGOU
        else -> Route.PASTE
    }
}

package com.suzu.test.ime.sender

/** Wire names recovered from WeType 4.0.2; no WeType identity or backend credentials. */
internal object WeChatProbeProtocol {
    const val TARGET = "com.tencent.mm"
    const val SEND_EMOJI = "send_big_emoji"
    const val VERIFY_FILE = "verify_file"
    const val VERIFY_IDENTITY = "verify_identity"
    const val VERIFY_IDENTITY_TOKEN = "verify_identity_token"
    const val CHECK_IDENTITY_TOKEN = "check_identity_token"
    const val LEGACY_SEND = "com.sogou.inputmethod.exp.commit"

    /** Hints decide whether to try a non-sending identity check, not whether sending is authorized. */
    fun supportsIdentityPreflight(newKeyboard: Boolean, identityAbility: Long): Boolean =
        newKeyboard && identityAbility != 0L

    fun replyCode(value: Any?): Long? = when (value) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

    fun fileKey(action: String, pfd: Boolean): String = when (action) {
        SEND_EMOJI -> if (pfd) "thumbPFD" else "thumbPath"
        VERIFY_FILE -> if (pfd) "pfd" else "path"
        else -> error("Not a file command: $action")
    }

    fun acceptsReply(expectedAction: String, expectedSession: Long, action: String, session: Long): Boolean =
        expectedAction == action && expectedSession == session

    /** Metadata only: never stringify, hash, retain or export the identifier/token itself. */
    fun fieldSummary(key: String, present: Boolean, value: Any?): String = when {
        !present -> "$key: present=false"
        value == null -> "$key: present=true type=null"
        value is String -> "$key: present=true type=String length=${value.length} empty=${value.isEmpty()}"
        else -> "$key: present=true type=${value.javaClass.simpleName}（非 String，不读取内容）"
    }

    fun replyVerdict(action: String, code: Long?, identityValue: Any? = null, withToken: Boolean = false): String = when (action) {
        VERIFY_FILE -> when (code) {
            0L -> "文件验证通过；仅证明本次文件验证，不代表身份或发送通过。此命令不发送表情。"
            null -> "缺少错误码，文件验证结果未确认。此命令不发送表情。"
            else -> "文件验证未通过（code=$code），不据此推断身份结果。此命令不发送表情。"
        }
        VERIFY_IDENTITY -> when {
            code == null -> "缺少错误码，身份检查结果未确认。此命令不发送表情。"
            code == 0L -> "本次 verify_identity 返回 0；未进行令牌验证，不能保证发送获准。此命令不发送表情。"
            identityValue is String && identityValue.isNotEmpty() ->
                "收到非空身份标识；官方会继续身份流程，本实验未获取或验证令牌，认证未完成。此命令不发送表情。"
            else -> "身份检查未通过且未收到非空 String 标识；原因未确定，不能断言是签名拒绝。此命令不发送表情。"
        }
        SEND_EMOJI -> when (code) {
            0L -> "发送命令返回 0；是否真正出现表情仍以当前聊天为准。"
            null -> "缺少错误码，发送结果未确认；请查看当前聊天。"
            else -> if (withToken) "携带已验证 i_t 的发送未成功（code=$code）；未自动重发或转搜狗。"
                else "发送未成功（code=$code）；当前请求不携带 i_t，不能仅凭错误码确定拒绝原因。"
        }
        VERIFY_IDENTITY_TOKEN -> when (code) {
            0L -> "微信返回令牌验证 code=0；接下来仍需携带 i_t 的图片发送及聊天结果验证。"
            null -> "缺少有效错误码，令牌验证结果未确认；不提交图片。"
            else -> "微信令牌验证未通过（code=$code）；不提交图片、不转搜狗。"
        }
        CHECK_IDENTITY_TOKEN -> if (code == 0L) "微信确认缓存令牌仍有效；此命令不发送图片。"
            else "缓存未获微信确认（code=${code ?: "缺失"}）；图片尚未提交，将继续认证。"
        else -> "未解释的命令回执。"
    }
}

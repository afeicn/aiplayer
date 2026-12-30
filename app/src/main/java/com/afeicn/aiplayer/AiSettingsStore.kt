package com.afeicn.aiplayer

import android.content.Context

/**
 * 兜底解析的设置：开关 + 接口地址 + API Key + 模型名。存本地 SharedPreferences。
 *
 * v1 明文存储（设置页已提示）；Key 只在兜底触发时发往 [baseUrl] 指向的接口。
 * 默认关闭——不配置、不开启就完全不调用模型，主路解析行为不变。
 */
class AiSettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("ai_settings", Context.MODE_PRIVATE)

    fun enabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)
    fun setEnabled(value: Boolean) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    fun apiKey(): String = prefs.getString(KEY_API, "").orEmpty()
    fun setApiKey(value: String) = prefs.edit().putString(KEY_API, value.trim()).apply()

    fun model(): String = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().ifBlank { DEFAULT_MODEL }
    fun setModel(value: String) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    /** 补全接口的完整 URL（OpenAI 兼容的 `/chat/completions`）。 */
    fun baseUrl(): String = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty().ifBlank { DEFAULT_BASE_URL }
    fun setBaseUrl(value: String) = prefs.edit().putString(KEY_BASE_URL, normalizeEndpoint(value)).apply()

    /** 是否具备调用条件：已开启且 Key 非空。 */
    fun usable(): Boolean = enabled() && apiKey().isNotBlank()

    companion object {
        const val DEFAULT_MODEL = "deepseek-chat"
        const val DEFAULT_BASE_URL = "https://api.deepseek.com/chat/completions"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_API = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_BASE_URL = "base_url"

        /**
         * 把用户填的地址规范成「补全接口的完整 URL」。
         *
         * 各家 OpenAI 兼容服务的写法不一样：有人给完整接口地址，有人只给基址
         * （`https://dashscope.aliyuncs.com/compatible-mode/v1`）。这里统一：缺协议补
         * `https://`，末尾不是 `/chat/completions` 就补上，多余斜杠去掉。
         */
        fun normalizeEndpoint(raw: String): String {
            var value = raw.trim().trimEnd('/')
            if (value.isEmpty()) return DEFAULT_BASE_URL
            if (!value.startsWith("http://", ignoreCase = true) && !value.startsWith("https://", ignoreCase = true)) {
                value = "https://$value"
            }
            return if (value.endsWith("/chat/completions", ignoreCase = true)) value
            else "$value/chat/completions"
        }
    }
}

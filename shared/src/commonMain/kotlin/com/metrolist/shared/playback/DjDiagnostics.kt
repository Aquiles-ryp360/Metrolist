package com.metrolist.shared.playback

import kotlin.concurrent.Volatile

/**
 * Development diagnostics for the DJ engine, kept in one commit so they can be dropped before a PR upstream.
 * Nothing is logged unless a platform installs [sink]; the Android debug build routes it to logcat under [TAG].
 * Lines never carry API keys, prompts or full AI answers.
 */
object DjDiagnostics {
    const val TAG = "MetrolistDJ"

    @Volatile
    var sink: ((String) -> Unit)? = null

    inline fun log(message: () -> String) {
        sink?.invoke(message())
    }

    // Error messages can echo request URLs, and some providers pass the key as a query parameter.
    fun describeError(
        error: Throwable,
        vararg secrets: String,
    ): String {
        var text = "${error::class.simpleName}: ${error.message.orEmpty()}"
        secrets.filter { it.length >= 4 }.forEach { text = text.replace(it, "***") }
        return text.replace(KEY_PARAMETER, "$1***").take(300)
    }

    private val KEY_PARAMETER = Regex("((?:key|api_key|apikey|token)=)[^&\\s\"]+", RegexOption.IGNORE_CASE)
}

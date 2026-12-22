/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.api.stems

/** What the voice separation server the user set up answers when it is asked whether it works. */
sealed interface DjStemServerStatus {
    data class Ready(
        val model: String,
        val device: String,
    ) : DjStemServerStatus

    data object InvalidAddress : DjStemServerStatus

    /** The address is plain HTTP and leads out of the local network, where the audio and the key could be read. */
    data object NeedsHttps : DjStemServerStatus

    data object KeyRejected : DjStemServerStatus

    data object Unreachable : DjStemServerStatus

    data object NotAStemServer : DjStemServerStatus
}

/** Present only on platforms whose DJ can use separated voices. */
interface DjStemServer {
    suspend fun check(): DjStemServerStatus
}

package com.metrolist.android.playback

/**
 * DJ mode (Phase Voz): the live music player the announcer ducks and speaks through. The player is built by
 * [MusicService], not by Koin, so it publishes itself here for the DI-built announcer to reach. Null when no
 * service is running, in which case the DJ simply stays silent.
 */
internal object DjVoiceover {
    @Volatile
    var player: AndroidPlaybackPlayer? = null
}

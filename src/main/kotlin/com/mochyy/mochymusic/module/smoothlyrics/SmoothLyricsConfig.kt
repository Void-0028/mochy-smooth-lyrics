package com.mochyy.mochymusic.module.smoothlyrics

import java.io.File
import java.util.Properties

/**
 * Persistent key-value configuration store for Smooth Lyrics.
 * Saved to a properties file so tokens survive Mochy restarts.
 */
object SmoothLyricsConfig {
    private val configFile: File by lazy {
        val base = System.getProperty("mochy.module.data.dir")
            ?: System.getProperty("java.io.tmpdir")
            ?: "."
        File(base, "smooth-lyrics.properties").apply {
            parentFile?.mkdirs()
        }
    }

    private val props = Properties()

    init {
        load()
    }

    @Synchronized
    fun load() {
        runCatching {
            if (configFile.exists()) {
                configFile.inputStream().use { props.load(it) }
            }
        }
    }

    @Synchronized
    fun save() {
        runCatching {
            configFile.parentFile?.mkdirs()
            configFile.outputStream().use { props.store(it, "Smooth Lyrics Configuration") }
        }
    }

    @Synchronized
    fun get(key: String, default: String = ""): String =
        props.getProperty(key, default).orEmpty().trim()

    @Synchronized
    fun set(key: String, value: String) {
        props.setProperty(key, value.trim())
        save()
    }

    var appleMusicMediaUserToken: String
        get() = get("apple_music_media_user_token")
        set(value) = set("apple_music_media_user_token", value)

    var appleMusicDevToken: String
        get() = get("apple_music_dev_token")
        set(value) = set("apple_music_dev_token", value)

    var spotifySpDc: String
        get() = get("spotify_sp_dc")
        set(value) = set("spotify_sp_dc", value)

    var musixmatchUserToken: String
        get() = get("musixmatch_user_token")
        set(value) = set("musixmatch_user_token", value)

    var musixmatchTokenExpiryMs: Long
        get() = get("musixmatch_token_expiry_ms", "0").toLongOrNull() ?: 0L
        set(value) = set("musixmatch_token_expiry_ms", value.toString())
}

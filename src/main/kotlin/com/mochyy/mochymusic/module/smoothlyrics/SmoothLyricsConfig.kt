package com.mochyy.mochymusic.module.smoothlyrics

import com.mochyy.mochymusic.module.ModuleStorage
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent configuration backed by Mochy's sandbox-safe [ModuleStorage].
 * Every setting and auto-fetched token survives Mochy restarts.
 */
object SmoothLyricsConfig {
    @Volatile
    private var storage: ModuleStorage? = null
    private val memory = ConcurrentHashMap<String, String>()

    fun attach(moduleStorage: ModuleStorage) {
        storage = moduleStorage
        for ((k, v) in memory) {
            runCatching { moduleStorage.set(k, v) }
        }
    }

    fun get(key: String, default: String = ""): String {
        val fromStorage = runCatching { storage?.get(key) }.getOrNull()
        if (!fromStorage.isNullOrBlank()) return fromStorage.trim()
        return memory[key]?.trim().takeUnless { it.isNullOrEmpty() } ?: default
    }

    fun set(key: String, value: String) {
        val clean = value.trim()
        memory[key] = clean
        runCatching { storage?.set(key, clean.ifEmpty { null }) }
    }

    var timingMode: String
        get() = get("timing_mode", "exact").lowercase()
        set(value) = set("timing_mode", value)

    var romanizeMode: String
        get() = get("romanize_mode", "off").lowercase()
        set(value) = set("romanize_mode", value)

    var preserveAgents: Boolean
        get() = get("preserve_agents", "true").equals("true", ignoreCase = true)
        set(value) = set("preserve_agents", value.toString())

    var appleMusicMediaUserToken: String
        get() = get("apple_music_media_user_token")
        set(value) = set("apple_music_media_user_token", value)

    var appleMusicDevTokenOverride: String
        get() = get("apple_music_dev_token")
        set(value) = set("apple_music_dev_token", value)

    var cachedAppleDevToken: String
        get() = get("cached_apple_dev_token")
        set(value) = set("cached_apple_dev_token", value)

    var appleStorefront: String
        get() = get("apple_storefront")
        set(value) = set("apple_storefront", value.lowercase())

    var musixmatchUserToken: String
        get() = get("musixmatch_user_token")
        set(value) = set("musixmatch_user_token", value)

    var musixmatchTokenExpiryMs: Long
        get() = get("musixmatch_token_expiry_ms", "0").toLongOrNull() ?: 0L
        set(value) = set("musixmatch_token_expiry_ms", value.toString())
}

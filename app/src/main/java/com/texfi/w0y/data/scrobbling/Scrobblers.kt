package com.texfi.w0y.data.scrobbling

import android.util.Log
import com.texfi.w0y.data.SettingsRepository
import com.texfi.w0y.data.SongItem
import com.texfi.w0y.data.W0ySettings
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Трек для скробблера: только то, что уходит в чужие API. */
data class ScrobbleTrack(
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long?,
)

fun SongItem.toScrobbleTrack(durationMs: Long? = null) = ScrobbleTrack(title, artist, album, durationMs)

/**
 * ListenBrainz: JSON на submit-listens, токен в заголовке.
 *
 * Возвращает код HTTP, чтобы вызывающий отличал отказ токена (401) от
 * временной ошибки сети; 0 — ответа не было вовсе.
 */
class ListenBrainzClient(
    private val http: OkHttpClient,
) {
    fun playingNow(
        token: String,
        track: ScrobbleTrack,
    ): Int {
        val body = "{\"listen_type\":\"playing_now\",\"payload\":[{\"track_metadata\":${metadata(track)}}]}"
        return post(token, body)
    }

    fun submit(
        token: String,
        track: ScrobbleTrack,
        listenedAtSec: Long,
    ): Int {
        val body =
            "{\"listen_type\":\"single\",\"payload\":[{\"listened_at\":$listenedAtSec," +
                "\"track_metadata\":${metadata(track)}}]}"
        return post(token, body)
    }

    private fun metadata(track: ScrobbleTrack): String {
        val duration = track.durationMs?.takeIf { it > 0 }?.let { "\"duration_ms\":$it," }.orEmpty()
        val release =
            track.album
                ?.takeIf { it.isNotBlank() }
                ?.let { "\"release_name\":\"${escape(it)}\"," }
                .orEmpty()
        return "{\"artist_name\":\"${escape(track.artist)}\",\"track_name\":\"${escape(track.title)}\"," +
            "$release\"additional_info\":{${duration}\"submission_client\":\"w0y\"}}"
    }

    private fun post(
        token: String,
        body: String,
    ): Int =
        try {
            val request =
                Request
                    .Builder()
                    .url(API_URL)
                    .post(body.toRequestBody(JSON))
                    .addHeader("Authorization", "Token $token")
                    .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) Log.w(TAG, "ListenBrainz: ${response.code}")
                response.code
            }
        } catch (error: Exception) {
            Log.w(TAG, "ListenBrainz: сеть недоступна", error)
            0
        }

    companion object {
        private const val TAG = "ListenBrainz"
        private const val API_URL = "https://api.listenbrainz.org/1/submit-listens"
        private val JSON = "application/json".toMediaType()

        fun escape(text: String): String =
            buildString {
                for (c in text) {
                    when (c) {
                        '\\' -> append("\\\\")
                        '"' -> append("\\\"")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                    }
                }
            }
    }
}

/**
 * Last.fm (и совместимые по API сервисы): подпись MD5 от отсортированных
 * параметров с секретом в конце, сессия — ключом после входа в браузере.
 */
class LastFmClient(
    private val http: OkHttpClient,
) {
    /** Токен первого шага входа: его Last.fm показывает на странице подтверждения. */
    fun requestToken(
        apiKey: String,
        secret: String,
    ): String? = call("auth.getToken", apiKey, secret)?.optString("token")?.takeIf { it.isNotBlank() }

    fun requestSession(
        apiKey: String,
        secret: String,
        token: String,
    ): String? =
        call("auth.getSession", apiKey, secret, "token" to token)
            ?.optJSONObject("session")
            ?.optString("key")
            ?.takeIf { it.isNotBlank() }

    fun nowPlaying(
        apiKey: String,
        secret: String,
        sessionKey: String,
        track: ScrobbleTrack,
    ): Boolean = update("track.updateNowPlaying", apiKey, secret, sessionKey, track, null) != null

    fun scrobble(
        apiKey: String,
        secret: String,
        sessionKey: String,
        track: ScrobbleTrack,
        listenedAtSec: Long,
    ): Boolean = update("track.scrobble", apiKey, secret, sessionKey, track, listenedAtSec) != null

    private fun update(
        method: String,
        apiKey: String,
        secret: String,
        sessionKey: String,
        track: ScrobbleTrack,
        timestamp: Long?,
    ): JSONObject? {
        val extra =
            buildList {
                add("artist" to track.artist)
                add("track" to track.title)
                track.album?.takeIf { it.isNotBlank() }?.let { add("album" to it) }
                track.durationMs?.takeIf { it > 0 }?.let { add("duration" to (it / 1000).toString()) }
                timestamp?.let { add("timestamp" to it.toString()) }
            }
        return call(method, apiKey, secret, "sk" to sessionKey, *extra.toTypedArray())
    }

    private fun call(
        method: String,
        apiKey: String,
        secret: String,
        vararg params: Pair<String, String>,
    ): JSONObject? =
        try {
            val all =
                linkedMapOf(
                    "method" to method,
                    "api_key" to apiKey,
                ) + params
            val sig =
                MessageDigest
                    .getInstance("MD5")
                    .digest((all.toSortedMap().entries.joinToString("") { it.key + it.value } + secret).toByteArray())
                    .joinToString("") { "%02x".format(Locale.ROOT, it) }
            val form =
                FormBody
                    .Builder()
                    .apply {
                        all.forEach { (name, value) -> add(name, value) }
                        add("api_sig", sig)
                        add("format", "json")
                    }.build()
            val request =
                Request
                    .Builder()
                    .url(API_URL)
                    .post(form)
                    .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (!response.isSuccessful || json?.has("error") == true) {
                    Log.w(TAG, "$method: ${response.code} ${json?.optString("message").orEmpty()}")
                    null
                } else {
                    json
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "$method: сеть недоступна", error)
            null
        }

    companion object {
        private const val TAG = "LastFm"
        private const val API_URL = "https://ws.audioscrobbler.com/2.0/"
    }
}

/**
 * Скробблинг из плеера: «сейчас играет» при старте трека и отправка
 * прослушивания, когда правило [com.texfi.w0y.data.ListenRule] засчитало его.
 *
 * Сеть уходит в свой scope: очередь воспроизведения не должна ждать
 * Last.fm, а упавшая отправка не должна ничего ломать в плеере.
 */
@Singleton
class ScrobbleManager @Inject constructor(
    http: OkHttpClient,
    private val settings: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listenBrainz = ListenBrainzClient(http)
    private val lastFm = LastFmClient(http)
    private var cached: W0ySettings? = null

    private fun config(block: (W0ySettings) -> Unit) {
        scope.launch {
            val current = cached ?: settings.settings.first().also { cached = it }
            block(current)
        }
    }

    /** Сбросить кэш настроек после их изменения. */
    fun invalidate() {
        cached = null
    }

    fun nowPlaying(
        song: SongItem,
        durationMs: Long?,
    ) = config { s ->
        val track = song.toScrobbleTrack(durationMs)
        if (s.listenBrainzToken.isNotBlank()) listenBrainz.playingNow(s.listenBrainzToken, track)
        if (s.lastFmSessionKey.isNotBlank() && s.lastFmApiKey.isNotBlank()) {
            lastFm.nowPlaying(s.lastFmApiKey, s.lastFmSecret, s.lastFmSessionKey, track)
        }
    }

    fun scrobbled(
        song: SongItem,
        startedAtMs: Long,
        durationMs: Long?,
    ) = config { s ->
        val track = song.toScrobbleTrack(durationMs)
        val listenedAtSec = startedAtMs / 1000
        if (s.listenBrainzToken.isNotBlank()) listenBrainz.submit(s.listenBrainzToken, track, listenedAtSec)
        if (s.lastFmSessionKey.isNotBlank() && s.lastFmApiKey.isNotBlank()) {
            lastFm.scrobble(s.lastFmApiKey, s.lastFmSecret, s.lastFmSessionKey, track, listenedAtSec)
        }
    }
}

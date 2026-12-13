package com.texfi.w0y.bridge

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import com.texfi.w0y.data.LibraryRepository
import com.texfi.w0y.data.SongItem
import com.texfi.w0y.data.YouTubeRepository
import com.texfi.w0y.playback.PlayerConnection
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * Мост для лаунчера по Messenger-контракту [W0yBridge].
 *
 * Сервис защищён signature-permission в манифесте: звать может только
 * приложение, подписанное тем же ключом. Тяжёлая работа (поиск, резолв
 * трека) уходит в IO, ответы шлются в Messenger подписчика.
 */
@AndroidEntryPoint
class LauncherBridgeService : Service() {
    @Inject lateinit var player: PlayerConnection

    @Inject lateinit var youtube: YouTubeRepository

    @Inject lateinit var library: LibraryRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Подписчики живут на главном потоке: так их список не гоняет гонки. */
    private val subscribers = LinkedHashMap<Messenger, IBinder.DeathRecipient>()

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    }
    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != W0yBridge.ACTION) return null
        return messenger.binder
    }

    override fun onDestroy() {
        scope.cancel()
        subscribers.keys.forEach { runCatching { it.binder.unlinkToDeath(subscribers[it]!!, 0) } }
        subscribers.clear()
        super.onDestroy()
    }

    private fun handle(msg: Message) {
        when (msg.what) {
            W0yBridge.MSG_HELLO -> {
                val data = Bundle().apply {
                    putString("versionName", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())
                }
                reply(msg, W0yBridge.CB_VERSION, W0yBridge.CONTRACT_VERSION, data)
            }
            W0yBridge.MSG_PING -> reply(msg, W0yBridge.CB_PONG, msg.arg1, null)
            W0yBridge.MSG_SUBSCRIBE -> subscribe(msg.replyTo)
            W0yBridge.MSG_UNSUBSCRIBE -> unsubscribe(msg.replyTo)
            W0yBridge.MSG_GET_STATE -> snapshot(msg.replyTo)
            W0yBridge.MSG_PLAY_PAUSE -> player.togglePlayPause()
            W0yBridge.MSG_NEXT -> player.skipNext()
            W0yBridge.MSG_PREV -> player.skipPrevious()
            W0yBridge.MSG_PLAY_TRACK -> {
                val id = msg.data?.getString("videoId").orEmpty()
                if (!id.matches(VIDEO_ID)) {
                    reply(msg, W0yBridge.CB_ERROR, W0yBridge.ERR_BAD_REQUEST, Bundle().apply { putString("detail", "bad videoId") })
                } else {
                    scope.launch {
                        val song = runCatching { youtube.songDetails(id) }.getOrNull()
                        if (song == null) {
                            reply(msg, W0yBridge.CB_ERROR, W0yBridge.ERR_NOT_READY, Bundle().apply { putString("detail", "track not found") })
                        } else {
                            player.play(listOf(song), 0)
                        }
                    }
                }
            }
            W0yBridge.MSG_SEARCH -> {
                val query = msg.data?.getString("query").orEmpty()
                val requestId = msg.arg1
                if (query.isBlank() || query.length > 200) {
                    reply(msg, W0yBridge.CB_ERROR, W0yBridge.ERR_BAD_REQUEST, Bundle().apply { putString("detail", "bad query") })
                } else {
                    scope.launch {
                        val songs = runCatching { youtube.searchSongs(query) }.getOrDefault(emptyList())
                        reply(msg, W0yBridge.CB_SEARCH, requestId, searchBundle(songs, "search"))
                    }
                }
            }
            W0yBridge.MSG_RECENT -> {
                val requestId = msg.arg1
                val limit = msg.arg2.coerceIn(1, 100)
                scope.launch {
                    val songs = runCatching { library.recent.first() }.getOrDefault(emptyList()).take(limit)
                    reply(msg, W0yBridge.CB_SEARCH, requestId, searchBundle(songs, "recent"))
                }
            }
            W0yBridge.MSG_MOOD -> {
                // Подбор по настроению появится вместе с mood-движком.
                reply(msg, W0yBridge.CB_ERROR, W0yBridge.ERR_NOT_READY, Bundle().apply { putString("detail", "mood not available yet") })
            }
            else -> reply(msg, W0yBridge.CB_ERROR, W0yBridge.ERR_UNKNOWN_CMD, null)
        }
    }

    private fun searchBundle(songs: List<SongItem>, source: String): Bundle {
        val top = songs.take(25)
        return Bundle().apply {
            putString("source", source)
            putStringArray("ids", top.map { it.id }.toTypedArray())
            putStringArray("titles", top.map { it.title }.toTypedArray())
            putStringArray("artists", top.map { it.artist }.toTypedArray())
        }
    }

    private fun subscribe(callback: Messenger?) {
        if (callback == null) return
        if (!subscribers.containsKey(callback)) {
            val death =
                IBinder.DeathRecipient {
                    handler.post { subscribers.remove(callback) }
                }
            runCatching { callback.binder.linkToDeath(death, 0) }.onFailure { return }
            subscribers[callback] = death
        }
        snapshot(callback)
    }

    private fun unsubscribe(callback: Messenger?) {
        val death = subscribers.remove(callback) ?: return
        runCatching { callback!!.binder.unlinkToDeath(death, 0) }
    }

    /** Отправить подписчику текущее состояние, трек и очередь. */
    private fun snapshot(target: Messenger?) {
        val to = target ?: return
        val state = player.state.value
        send(
            to,
            Message.obtain(null, W0yBridge.CB_STATE, 0, 0).apply {
                data =
                    Bundle().apply {
                        putBoolean("isPlaying", state.isPlaying)
                        putLong("positionMs", player.positionMs())
                        putFloat("speed", player.playbackSpeed)
                        putLong("elapsedRealtime", android.os.SystemClock.elapsedRealtime())
                        putInt("queueIndex", state.currentIndex)
                        putBoolean("shuffle", state.shuffle)
                        putInt("repeat", state.repeatMode)
                    }
            },
        )
        state.song?.let { send(to, trackMessage(it)) }
        state.queue.chunked(W0yBridge.QUEUE_CHUNK).forEachIndexed { index, chunk ->
            send(
                to,
                Message.obtain(null, W0yBridge.CB_QUEUE, 0, 0).apply {
                    data =
                        Bundle().apply {
                            putStringArray("ids", chunk.map { it.id }.toTypedArray())
                            putStringArray("titles", chunk.map { it.title }.toTypedArray())
                            putInt("total", state.queue.size)
                            putInt("chunkIndex", index)
                        }
                },
            )
        }
    }

    private fun trackMessage(song: SongItem): Message =
        Message.obtain(null, W0yBridge.CB_TRACK).apply {
            data =
                Bundle().apply {
                    putString("videoId", song.id)
                    putString("title", song.title)
                    putString("artist", song.artist)
                    putString("album", song.album)
                    putLong("durationMs", durationMs(song.durationText))
                    putString("durationText", song.durationText)
                    putString("artUri", song.thumbnailUrl)
                }
        }

    private fun reply(original: Message, what: Int, arg1: Int, data: Bundle?) {
        val callback = original.replyTo ?: return
        val message = Message.obtain(null, what, arg1, 0)
        message.data = data
        send(callback, message)
    }

    private fun send(target: Messenger, message: Message) {
        try {
            target.send(message)
        } catch (_: RemoteException) {
            handler.post { subscribers.keys.remove(target) }
        }
    }

    /**
     * Пуш изменений подписчикам: состояние и трек шлём при каждом шаге,
     * очередь — только когда она реально поменялась.
     */
    private fun pushChanges() {
        scope.launch {
            player.state
                .map { it.queue }
                .distinctUntilChanged()
                .collect { handler.post { if (subscribers.isNotEmpty()) snapshotAll() } }
        }
    }

    private fun snapshotAll() {
        subscribers.keys.toList().forEach { snapshot(it) }
    }

    override fun onCreate() {
        super.onCreate()
        pushChanges()
    }

    /** "3:45" / "1:02:03" → миллисекунды; мусор считается нулём. */
    private fun durationMs(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        var total = 0L
        for (part in text.split(':')) {
            val n = part.trim().toLongOrNull() ?: return 0L
            total = total * 60 + n
        }
        return total * 1000
    }

    private companion object {
        val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
    }
}

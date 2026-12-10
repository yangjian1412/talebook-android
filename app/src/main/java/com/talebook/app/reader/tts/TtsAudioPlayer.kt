package com.talebook.app.reader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

private const val TAG = "TaleTts"

/**
 * 播放取回来的音频字节。
 *
 * 联网引擎返回的是一句的 MP3/WAV，也就几十到几百 KB，
 * 所以只在内存里交给MediaPlayer，不落盘、也不留缓存文件。
 *
 * 「这句念完了」不能只认 onCompletion：Edge 那种没有长度信息的 MP3 流（`audio-24khz-48kbitrate-mono-mp3`）
 * 播完之后，MediaPlayer 常常是给 onError 而不是给 onCompletion —— 声音其实整句都念完了。
 * 那种情况在这里按念完处理：当成失败会让上层把引擎换成手机内置的，
 * 听起来就是「Edge 念完一句之后突然换成内置的声音」。
 * 两个回调都没来（少数机型会这样）时用轮询兜底：播放停下来了就算这一句过完了。
 */
class TtsAudioPlayer(context: Context, private val listener: TtsListener) {

    private val focus = TtsAudioFocus(
        context,
        onLost = { listener.onAudioFocusLost() },
        onRegained = { listener.onAudioFocusRegained() }
    )
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var playingId: String? = null

    /** 这句是不是真的出声了（在 onPrepared 里调过 start() 才算）。 */
    private var startedPlaying = false

    /** 出声到现在的毫秒数：用来分清「停下来了」是放完了还是根本没出声。 */
    private var startedAtMs = 0L

    /** 把这一句交给播放器的时间：用来处理「准备阶段一直没回音」卡住整次朗读的情况。 */
    private var requestedAtMs = 0L

    /** 连续几次读到「没在播」才认定这句结束，避免刚 start() 的那一瞬间被当成结束。 */
    private var idleTicks = 0

    /** 开始播放这一句；返回 false 表示没能开始。 */
    fun play(utteranceId: String, bytes: ByteArray): Boolean {
        releasePlayer()
        if (bytes.isEmpty()) return false
        focus.request()
        val result = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(BytesDataSource(bytes))
                setOnPreparedListener { ready ->
                    if (playingId != utteranceId) return@setOnPreparedListener
                    startedPlaying = true
                    startedAtMs = SystemClock.elapsedRealtime()
                    idleTicks = 0
                    ready.start()
                    listener.onSpeakStarted(utteranceId)
                }
                setOnCompletionListener {
                    if (playingId == utteranceId) finishSentence(utteranceId)
                }
                setOnErrorListener { _, what, extra ->
                    if (playingId != utteranceId) return@setOnErrorListener true
                    if (startedPlaying) {
                        // 已经念出过声音了：这种报错基本都出现在流式音频的结尾，算念完，不算失败。
                        Log.w(TAG, "这句播完时 MediaPlayer 报错 what=$what extra=$extra，按念完处理 id=$utteranceId")
                        finishSentence(utteranceId)
                    } else {
                        Log.w(TAG, "这句的音频一直没出声 what=$what extra=$extra id=$utteranceId")
                        endOfSentence()
                        listener.onSpeakFailed("音频播放失败")
                    }
                    true
                }
                player = this
                playingId = utteranceId
                requestedAtMs = SystemClock.elapsedRealtime()
                prepareAsync()
                handler.postDelayed(endWatcher, END_POLL_MS)
            }
        }
        if (result.isFailure) {
            endOfSentence()
            Log.w(TAG, "这句的音频交不出去：${result.exceptionOrNull()}")
        }
        return result.isSuccess
    }

    /** 停下正在播的这句；不算读完，所以不会触发完成回调。 */
    fun stop() {
        releasePlayer()
    }

    /** 不再播了，连音频焦点一起放掉。 */
    fun release() {
        releasePlayer()
        focus.abandon()
    }

    /**
     * 没有播放完成回调时的兜底，也是「准备阶段没回音」的兜底。
     *
     * 播着的一直问到不播为止，那就是这一句过完了；音频都在内存里，
     * 不会有网络缓冲造成的「暂时没在播」，所以连续 END_IDLE_TICKS 次问到不播就可以定论。
     * 还没出声的那一段是在等 prepareAsync：太久了就报失败，别让整次朗读卡在那里。
     */
    private val endWatcher = object : Runnable {
        override fun run() {
            val current = player ?: return
            val utteranceId = playingId ?: return
            if (!startedPlaying) {
                val waitingMs = SystemClock.elapsedRealtime() - requestedAtMs
                if (waitingMs < PREPARE_TIMEOUT_MS) {
                    handler.postDelayed(this, END_POLL_MS)
                    return
                }
                Log.w(TAG, "这句的音频等了 ${waitingMs}ms 还没准备好，算失败 id=$utteranceId")
                endOfSentence()
                listener.onSpeakFailed("音频播放失败")
                return
            }
            if (runCatching { current.isPlaying }.getOrDefault(true)) {
                idleTicks = 0
                handler.postDelayed(this, END_POLL_MS)
                return
            }
            idleTicks += 1
            if (idleTicks < END_IDLE_TICKS) {
                handler.postDelayed(this, END_POLL_MS)
                return
            }
            val playedMs = SystemClock.elapsedRealtime() - startedAtMs
            if (playedMs < REALLY_PLAYED_MS) {
                Log.w(TAG, "这句只跑了 ${playedMs}ms 就停了，算这句失败 id=$utteranceId")
                endOfSentence()
                listener.onSpeakFailed("音频播放失败")
            } else {
                Log.w(TAG, "这句没等到播放完成的回调，按念完处理 id=$utteranceId")
                finishSentence(utteranceId)
            }
        }
    }

    private fun finishSentence(utteranceId: String) {
        endOfSentence()
        listener.onSpeakFinished(utteranceId)
    }

    /** 这一句不再算了：不再轮询，也不让旧播放器的事件再交出来。 */
    private fun endOfSentence() {
        handler.removeCallbacks(endWatcher)
        playingId = null
        startedPlaying = false
        startedAtMs = 0L
        requestedAtMs = 0L
        idleTicks = 0
    }

    private fun releasePlayer() {
        endOfSentence()
        player?.let { current ->
            runCatching { if (current.isPlaying) current.stop() }
            runCatching { current.release() }
        }
        player = null
    }

    private companion object {

        /** 兜底轮询的间隔。 */
        const val END_POLL_MS = 300L

        /** 连续几次问都「没在播」才算这句结束。 */
        const val END_IDLE_TICKS = 3

        /** 出声至少要超过这么久才算真的念过，否则算这句失败。 */
        const val REALLY_PLAYED_MS = 600L

        /** 等 prepareAsync 的上限：超过就算这一句失败，别让整次朗读卡住。 */
        const val PREPARE_TIMEOUT_MS = 10_000L
    }
}

/** 让MediaPlayer直接读内存里的字节，不用先写成文件。 */
private class BytesDataSource(private val bytes: ByteArray) : MediaDataSource() {

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val start = position.toInt()
        if (start >= bytes.size) return -1
        val length = minOf(size, bytes.size - start)
        System.arraycopy(bytes, start, buffer, offset, length)
        return length
    }

    override fun getSize(): Long = bytes.size.toLong()

    override fun close() = Unit
}

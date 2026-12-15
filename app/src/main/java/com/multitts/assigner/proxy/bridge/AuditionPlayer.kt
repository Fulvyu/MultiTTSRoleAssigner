package com.multitts.assigner.proxy.bridge

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 轻量 WAV 真声试听播放器：使用 Android 原生 MediaPlayer 播放已拼接的 WAV 字节，
 * 自动防并发重叠与清理临时缓存文件，供“音色试听”与“多角色对话试听”使用。
 */
object AuditionPlayer {
    private var mediaPlayer: MediaPlayer? = null
    private var lastTempFile: File? = null

    suspend fun playWavBytes(
        context: Context,
        wavBytes: ByteArray,
        onFinished: (Boolean, String?) -> Unit = { _, _ -> }
    ) {
        stop()
        val tempFile = withContext(Dispatchers.IO) {
            val file = File(context.cacheDir, "audition_${System.currentTimeMillis()}.wav")
            file.writeBytes(wavBytes)
            file
        }
        withContext(Dispatchers.Main) {
            lastTempFile = tempFile
            runCatching {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(tempFile.absolutePath)
                    setOnCompletionListener { mp ->
                        runCatching { mp.release() }
                        if (mediaPlayer === mp) mediaPlayer = null
                        tempFile.delete()
                        onFinished(true, null)
                    }
                    setOnErrorListener { mp, what, extra ->
                        runCatching { mp.release() }
                        if (mediaPlayer === mp) mediaPlayer = null
                        tempFile.delete()
                        onFinished(false, "音频播放异常 ($what/$extra)")
                        true
                    }
                    prepare()
                    start()
                }
                mediaPlayer = player
            }.onFailure { err ->
                tempFile.delete()
                onFinished(false, err.message ?: "无法初始化播放器")
            }
        }
    }

    fun stop() {
        runCatching {
            mediaPlayer?.let { mp ->
                if (mp.isPlaying) mp.stop()
                mp.release()
            }
        }
        mediaPlayer = null
        runCatching { lastTempFile?.delete() }
        lastTempFile = null
    }
}

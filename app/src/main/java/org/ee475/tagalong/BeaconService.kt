package org.ee475.tagalong

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Beacon mode: this phone plays the coded-gap beacon, for the person who is followed.
 * Plays assets/gap-beacon.wav (byte-identical copy of BeaconLoop 1.1's "Gap test 18-22 kHz",
 * SHA-256 e182fdde..., stereo 48 kHz 16-bit, 12.288 s) as an endless static AudioTrack loop, the same
 * way BeaconLoop's LoopService does: media volume, no gain change, no processing of the samples.
 * A foreground service, so it keeps playing with the screen off. Never run it on the phone that
 * receives (Pico + RX4): the receiver must not emit sound (MainActivity refuses that).
 */
class BeaconService : Service() {
    companion object {
        const val ASSET = "gap-beacon.wav"
        private const val CHANNEL = "beacon"
        private const val ACTION_STOP = "org.ee475.tagalong.BEACON_STOP"
        @Volatile var playing = false; private set
        @Volatile var status = "信标没在播放"; private set

        fun start(context: Context) {
            val i = Intent(context, BeaconService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, BeaconService::class.java).setAction(ACTION_STOP))
        }
    }

    private var track: AudioTrack? = null
    private var focus: AudioFocusRequest? = null
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        foreground()
        if (track == null) {
            try {
                play()
            } catch (e: Exception) {
                status = "信标播放失败：${e.message}"
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun attributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()

    /** Minimal RIFF/WAVE reader for the bundled file: PCM 16-bit only. */
    private class Wav(val pcm: ByteArray, val rate: Int, val channels: Int) {
        val frames get() = pcm.size / (2 * channels)
    }

    private fun readWav(): Wav {
        val bytes = assets.open(ASSET).use { it.readBytes() }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") throw IOException("不是 WAV 文件")
        var pos = 12
        var rate = 0; var channels = 0; var bits = 0; var format = 0
        var data: ByteArray? = null
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt ") {
                format = b.getShort(body).toInt(); channels = b.getShort(body + 2).toInt()
                rate = b.getInt(body + 4); bits = b.getShort(body + 14).toInt()
            } else if (id == "data") {
                data = bytes.copyOfRange(body, minOf(body + size, bytes.size))
            }
            pos = body + size + (size and 1)
        }
        if (format != 1 || bits != 16 || channels !in 1..2 || rate <= 0 || data == null) {
            throw IOException("只支持 16 位 PCM WAV（格式 $format，$bits 位，$channels 声道）")
        }
        return Wav(data, rate, channels)
    }

    private fun play() {
        val wav = readWav()
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes()).build()
        if (audio.requestAudioFocus(f) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) throw IOException("别的 App 正在占用音频")
        focus = f
        val mask = if (wav.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(wav.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder().setAudioAttributes(attributes())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(wav.rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(maxOf(wav.pcm.size, min)).build()
        try {
            if (t.write(wav.pcm, 0, wav.pcm.size, AudioTrack.WRITE_BLOCKING) != wav.pcm.size) throw IOException("音频缓冲写入失败")
            if (t.setLoopPoints(0, wav.frames, -1) != AudioTrack.SUCCESS) throw IOException("手机不支持循环播放这个缓冲")
            t.play()
        } catch (e: Exception) {
            t.release(); throw e
        }
        track = t
        playing = true
        status = String.format(java.util.Locale.US, "信标播放中：间隙测试 18–22 kHz（%d Hz，%s，%.3f s 循环）。用音量键调媒体音量",
            wav.rate, if (wav.channels == 1) "单声道" else "立体声", wav.frames / wav.rate.toDouble())
        notifyNow()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BeaconService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Tagalong 信标").setContentText(if (playing) "正在播放间隙测试声 18–22 kHz" else "准备中…")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build()).build()
    }

    private fun foreground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "信标播放", NotificationManager.IMPORTANCE_LOW)
            .apply { setSound(null, null) })
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, notification())
    }

    private fun notifyNow() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1, notification())
    }

    override fun onDestroy() {
        track?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        track = null
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        playing = false
        if (!status.startsWith("信标播放失败")) status = "信标已停止"
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

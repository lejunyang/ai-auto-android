package dev.aiauto.fixture

/**
 * 功能用途：虚拟屏声音转发验收用的提示音页，可见期间循环播放 440Hz 正弦波，让采集结果能按固定频率核对。
 *
 * extra `deny=true` 时声明禁止被采集，用来验证转发会尊重应用的设置。不使用麦克风，也不请求任何权限。
 */

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.sin

class ToneActivity : Activity() {
    private var track: AudioTrack? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deny = intent.getBooleanExtra(EXTRA_DENY, false)
        setContentView(TextView(this).apply { text = "TONE:$FREQUENCY_HZ deny=$deny" })
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setAllowedCapturePolicy(
                if (deny) AudioAttributes.ALLOW_CAPTURE_BY_NONE else AudioAttributes.ALLOW_CAPTURE_BY_ALL,
            )
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        // 整秒正好容纳整数个周期，循环衔接处不会产生杂音。
        val pcm = ShortArray(SAMPLE_RATE) {
            (sin(2 * PI * FREQUENCY_HZ * it / SAMPLE_RATE) * AMPLITUDE).toInt().toShort()
        }
        track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(pcm.size * Short.SIZE_BYTES)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
            .apply {
                write(pcm, 0, pcm.size)
                setLoopPoints(0, pcm.size, -1)
                play()
            }
    }

    override fun onDestroy() {
        track?.release()
        track = null
        super.onDestroy()
    }

    private companion object {
        const val EXTRA_DENY = "deny"
        const val SAMPLE_RATE = 48_000
        const val FREQUENCY_HZ = 440
        const val AMPLITUDE = 9_000
    }
}

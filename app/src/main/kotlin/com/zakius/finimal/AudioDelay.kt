@file:androidx.annotation.OptIn(
    androidx.media3.common.util.UnstableApi::class,
    androidx.media3.common.util.ExperimentalApi::class, // experimentalSetEnableMediaCodecBufferDecodeOnlyFlag
)

package com.zakius.finimal

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/**
 * Wireless headsets play audio late, by more than Android always accounts for. Video syncs to the
 * audio clock, so reporting that clock [App.prefs]' delay behind holds each frame back to match.
 * Applies only while a wireless output is connected; the speaker and wired outputs stay in sync.
 */
object AudioDelay {
    @Volatile private var wireless = false
    @Volatile private var ms = 0

    private val wirelessTypes = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST,
    )

    private var watching = false

    /** Called on the main thread when a wireless output connects or disconnects. */
    var onWirelessChanged: (() -> Unit)? = null

    /** Starts tracking outputs, once per process. The callback reports the outputs present at registration right away. */
    fun watch(context: Context) {
        ms = App.prefs.audioDelayMs
        if (watching) return
        watching = true
        // The callback is never unregistered, so register it on the application context rather than an activity.
        val am = context.applicationContext.getSystemService(AudioManager::class.java)
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            fun update() {
                val now = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in wirelessTypes }
                if (now != wireless) {
                    wireless = now
                    onWirelessChanged?.invoke()
                }
            }
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = update()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = update()
        }, android.os.Handler(android.os.Looper.getMainLooper()))
    }

    fun set(delayMs: Int) {
        App.prefs.audioDelayMs = delayMs
        ms = delayMs
    }

    val isWireless get() = wireless
    val us get() = if (wireless) ms * 1_000L else 0L

    /** Renderers whose audio clock runs [us] behind, with a [SeekVideoRenderer] for video. */
    fun renderers(context: Context) = object : DefaultRenderersFactory(context) {
        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
            // The settings DefaultRenderersFactory gives its own MediaCodecVideoRenderer; the rest are the builder's defaults.
            val builder = MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(codecAdapterFactory)
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
            // The decoder still decodes the frames before a seek target, but needn't hand them out to be dropped.
            if (Build.VERSION.SDK_INT >= 34) builder.experimentalSetEnableMediaCodecBufferDecodeOnlyFlag(true)
            out[out.indexOfFirst { it is MediaCodecVideoRenderer }] = SeekVideoRenderer(builder)
        }

        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
            val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
            return object : ForwardingAudioSink(sink) {
                override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                    val position = super.getCurrentPositionUs(sourceEnded)
                    return if (position == AudioSink.CURRENT_POSITION_NOT_SET) position else position - us
                }
            }
        }
    }
}

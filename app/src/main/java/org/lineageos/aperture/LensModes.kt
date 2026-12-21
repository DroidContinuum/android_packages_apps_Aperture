// SPDX-License-Identifier: Apache-2.0
package org.lineageos.aperture

import android.graphics.ImageFormat
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class LensMode(
    val size: Size, val fps: Int = 0, val bitrate: Int = 0, val aspect: String = "",
    val slowMotion: Boolean = false, val highSpeed: Boolean = false
) {
    // High-speed profiles describe the capture rate. The playback time base
    // is an output choice and never changes the sensor's fixed FPS range.
    val playbackFps get() = if (slowMotion) 30 else fps
    val speedLabel get() = "${fps / playbackFps}×"
    val video get() = fps > 0
    private val pixels get() = String.format(Locale.US, "%.2f MP", size.width * size.height / 1e6)
    private val dimensions get() = "${size.width} × ${size.height}"
    val label get() = if (slowMotion) "$speedLabel slow  ·  $dimensions  ·  $fps FPS"
        else if (video) "$dimensions  ·  $fps FPS"
        else "$pixels  ·  $aspect  ·  $dimensions"
}

/** CameraX qualities describe resolution classes. Use the actual lens and exact stream size. */
internal class LensModes(
    private val lens: String,
    private val streams: StreamConfigurationMap?,
    private val highSpeed: Boolean,
    private val fixedRates: Set<Int>,
) {
    // Sensor line alignment can change the nominal crop by a few pixels.
    private fun aspect(size: Size): String {
        val ratio = size.width.toDouble() / size.height
        for (denominator in 1..16) {
            val n = ratio * denominator
            if (abs(n - n.roundToInt()) <= n * .005) return "${n.roundToInt()}:$denominator"
        }
        return String.format(Locale.US, "%.2f:1", ratio)
    }

    private val photos by lazy {
        val sizes = streams?.getOutputSizes(ImageFormat.JPEG).orEmpty().toList() +
            streams?.getHighResolutionOutputSizes(ImageFormat.JPEG).orEmpty()
        sizes.distinct()
            .sortedWith(
                compareByDescending<Size> { it.width.toLong() * it.height }
                    .thenByDescending { it.width }
                    .thenByDescending { it.height }
            )
            .map { LensMode(it, aspect = aspect(it)) }
    }

    fun photoChoices(effectSizes: Set<Size>?): List<LensMode> {
        return if (effectSizes == null) photos else photos.filter { it.size in effectSizes }
    }

    // Profiles provide bitrates. Validate each preset against this lens's
    // stream map and the hardware encoder before offering it for recording.
    private fun profiles(vararg keys: Int) = keys.flatMap { key ->
        CamcorderProfile.getAll(lens, key)?.videoProfiles.orEmpty()
            .filter { it.codec == MediaRecorder.VideoEncoder.H264 && it.frameRate > 0 && it.bitrate > 0 }
            .map { LensMode(Size(it.width, it.height), it.frameRate, it.bitrate) }
    }.distinctBy { it.size to it.fps }

    private val presets by lazy {
        profiles(
            CamcorderProfile.QUALITY_QCIF, CamcorderProfile.QUALITY_QVGA,
            CamcorderProfile.QUALITY_CIF, CamcorderProfile.QUALITY_VGA,
            CamcorderProfile.QUALITY_480P, CamcorderProfile.QUALITY_720P,
            CamcorderProfile.QUALITY_1080P, CamcorderProfile.QUALITY_QHD,
            CamcorderProfile.QUALITY_2K, CamcorderProfile.QUALITY_2160P,
            CamcorderProfile.QUALITY_4KDCI,
        )
    }

    private val recorderSizes by lazy {
        streams?.getOutputSizes(MediaRecorder::class.java).orEmpty().toSet()
    }

    // A high-speed stream uses a separate Camera2 session. Neither an AE
    // range nor a high-speed encoder preset alone proves the combination.
    val fastModes by lazy {
        val map = streams
        if (!highSpeed || map == null) return@lazy emptyList<LensMode>()
        val sizes = map.highSpeedVideoSizes.toSet()
        profiles(
            CamcorderProfile.QUALITY_HIGH_SPEED_CIF, CamcorderProfile.QUALITY_HIGH_SPEED_VGA,
            CamcorderProfile.QUALITY_HIGH_SPEED_480P, CamcorderProfile.QUALITY_HIGH_SPEED_720P,
            CamcorderProfile.QUALITY_HIGH_SPEED_1080P, CamcorderProfile.QUALITY_HIGH_SPEED_2160P,
            CamcorderProfile.QUALITY_HIGH_SPEED_4KDCI,
        ).filter { mode ->
            mode.size in sizes && mode.size in recorderSizes &&
                Range(mode.fps, mode.fps) in map.getHighSpeedVideoFpsRangesFor(mode.size) &&
                canEncode(mode)
        }.map { it.copy(highSpeed = true) }
            .sortedWith(
                compareByDescending<LensMode> { it.size.width.toLong() * it.size.height }
                    .thenBy { it.fps }
            )
    }

    private fun supportsRegularRate(size: Size, fps: Int): Boolean {
        val map = streams ?: return false
        if (size !in recorderSizes || fps !in fixedRates) return false
        val ns = map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
        return ns > 0 && fps <= (1e9 / ns).roundToInt()
    }

    // CameraX uses standard encoder profiles. Do not fill holes between
    // listed frame rates, or treat 640x480 and 720x480 as the same stream.
    val regularPresets by lazy {
        presets.filter { supportsRegularRate(it.size, it.fps) && canEncode(it) }
    }

    // The exact Camera2 picker also covers outputs with no Android quality
    // constant. Choose a nearby preset only for bitrate, never for size or FPS.
    val recordingModes by lazy {
        val regular = recorderSizes.flatMap { size ->
            fixedRates.mapNotNull { fps ->
                // Leave sub-24 fps AE ranges available for low-light preview.
                if (fps < 24 || !supportsRegularRate(size, fps)) return@mapNotNull null
                val area = size.width.toLong() * size.height
                val preset = regularPresets.minWithOrNull(
                    compareBy<LensMode> { abs(it.size.width.toLong() * it.size.height - area) }
                        .thenBy { abs(it.fps - fps) }
                ) ?: return@mapNotNull null
                LensMode(size, fps, preset.bitrate).takeIf { canEncode(it) }
            }
        }
        (regular + fastModes).sortedWith(
            compareByDescending<LensMode> { it.size.width.toLong() * it.size.height }
                .thenBy { it.fps }
        )
    }

    private companion object {
        // PRIVATE is also used by preview surfaces. The hardware encoder
        // imposes separate dimension, throughput and bitrate limits.
        val encoders by lazy {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.mapNotNull { codec ->
                if (!codec.isEncoder || !codec.isHardwareAccelerated || codec.isAlias ||
                    MediaFormat.MIMETYPE_VIDEO_AVC !in codec.supportedTypes) return@mapNotNull null
                val caps = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) {
                    return@mapNotNull null
                }
                caps.videoCapabilities
            }
        }

        fun canEncode(mode: LensMode) = encoders.any {
            mode.bitrate in it.bitrateRange &&
                it.areSizeAndRateSupported(mode.size.width, mode.size.height, mode.fps.toDouble())
        }
    }
}

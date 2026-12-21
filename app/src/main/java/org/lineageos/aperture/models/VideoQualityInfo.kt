/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.aperture.models

import androidx.camera.video.Quality

/**
 * Video [Quality] info.
 * @param quality The quality
 * @param supportedFrameRates The supported frame rates for this quality
 * @param supportedDynamicRanges The supported dynamic ranges for this quality
 */
data class VideoQualityInfo(
    val quality: Quality,
    val supportedFrameRates: Set<FrameRate>,
    val supportedDynamicRanges: Set<VideoDynamicRange>,
) {
    fun defaultFrameRate(): FrameRate? {
        val preferred = if (quality == Quality.HD) FrameRate.FPS_24 else FrameRate.FPS_30
        return preferred.takeIf { it in supportedFrameRates }
            ?: FrameRate.FPS_30.takeIf { it in supportedFrameRates }
            ?: supportedFrameRates.minByOrNull { it.value }
    }
}

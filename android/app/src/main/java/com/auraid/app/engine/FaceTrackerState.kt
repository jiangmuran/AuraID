package com.auraid.app.engine

import com.auraid.app.data.MatchResult

/**
 * Normalized [0..1] face box in upright preview coordinates.
 */
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

data class TrackedFace(
    val trackId: Int,
    val rect: NormalizedRect,
    val detConfidence: Float,
    val match: MatchResult?,
    val isAnalyzing: Boolean,
    val hasChecked: Boolean = false,
    val bestRawCosine: Float? = null,
    val isLingering: Boolean = false,
    val lingerAlpha: Float = 1f
)

data class FrameAnalysisResult(
    val faces: List<TrackedFace>,
    val frameWidth: Int,
    val frameHeight: Int,
    val rotationDegrees: Int,
    val trackLatencyMs: Float,
    val extractLatencyMs: Float?,
    val fps: Float
)

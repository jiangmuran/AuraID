package com.auraid.app.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.auraid.app.data.FacePackStore
import com.auraid.app.data.MatchResult
import com.insightface.sdk.inspireface.InspireFace
import com.insightface.sdk.inspireface.base.ImageStream
import com.insightface.sdk.inspireface.base.Session

/**
 * Lightweight, low-power InspireFace real-time engine:
 *  - Every frame: LIGHT_TRACK mode (~10ms on mid-range CPU)
 *  - Feature extraction: lazy per trackId with cooldown & result caching
 *  - Direct YUV_420_888 -> NV21 zero-Bitmap path to eliminate GC jank
 */
class InspireFaceEngine(
    private val context: Context,
    private val store: FacePackStore
) {
    companion object {
        private const val TAG = "InspireFaceEngine"
        private const val MAX_TRACK_FACES = 20
        private const val DETECT_PIXEL_LEVEL = 640
        private const val MAX_EXTRACTS_PER_FRAME = 3
        private const val UNMATCHED_RETRY_MS = 260L
        private const val MATCHED_REFRESH_MS = 5_000L
        private const val TRACK_EXPIRE_MS = 4_000L
    }

    private data class TrackMemory(
        var match: MatchResult? = null,
        var bestRawCosine: Float? = null,
        var hasChecked: Boolean = false,
        var lastExtractAt: Long = 0L,
        var lastSeenAt: Long = 0L,
        var indexVersion: Long = -1L,
        var thresholdUsed: Float = -1f
    )

    @Volatile
    private var session: Session? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var initError: String? = null
        private set

    private val lock = Any()
    private val trackCache = HashMap<Int, TrackMemory>()
    private var nv21Buffer: ByteArray = ByteArray(0)
    private var uRowBuffer: ByteArray = ByteArray(0)
    private var vRowBuffer: ByteArray = ByteArray(0)
    private var lastFrameTimestamp = 0L
    private var smoothedFps = 0f

    fun initialize(): Boolean = synchronized(lock) {
        if (isReady && session != null) return true
        return try {
            InspireFace.SetLogLevel(InspireFace.LOG_NONE)
            val launched = InspireFace.QueryLaunchStatus() ||
                InspireFace.GlobalLaunch(context.applicationContext, InspireFace.PIKACHU)
            if (!launched) {
                initError = "InspireFace 模型加载失败 (Pikachu)"
                return false
            }
            val param = InspireFace.CreateCustomParameter()
                .enableRecognition(true)
                .enableFaceQuality(false)

            // TRACK_BY_DETECTION (ByteTrack) + detectPixelLevel=640:
            // engineered specifically for high-resolution small/distant & multi-face scenes.
            var created = InspireFace.CreateSession(
                param,
                InspireFace.DETECT_MODE_TRACK_BY_DETECTION,
                MAX_TRACK_FACES,
                DETECT_PIXEL_LEVEL,
                30
            )
            if (created == null) {
                // Fallback if device/resource only supports default pixel level
                created = InspireFace.CreateSession(
                    param,
                    InspireFace.DETECT_MODE_TRACK_BY_DETECTION,
                    MAX_TRACK_FACES,
                    -1,
                    30
                )
            }
            if (created == null) {
                initError = "InspireFace 会话创建失败"
                return false
            }

            try {
                InspireFace.SetTrackPreviewSize(created, DETECT_PIXEL_LEVEL)
                InspireFace.SetFaceDetectThreshold(created, 0.35f)
                InspireFace.SetFilterMinimumFacePixelSize(created, 16)
                InspireFace.SetTrackModeSmoothRatio(created, 0.03f)
                InspireFace.SetTrackModeNumSmoothCacheFrame(created, 3)
                InspireFace.SetTrackLostRecoveryMode(created, true)
            } catch (t: Throwable) {
                runCatching { InspireFace.ReleaseSession(created) }
                throw t
            }

            session = created
            isReady = true
            initError = null
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Init error", t)
            initError = t.message ?: "InspireFace 初始化异常"
            false
        }
    }

    fun clearTracks() = synchronized(lock) {
        trackCache.clear()
        session?.let { runCatching { InspireFace.ClearTrackingFace(it) } }
    }

    fun release() = synchronized(lock) {
        trackCache.clear()
        session?.let { runCatching { InspireFace.ReleaseSession(it) } }
        session = null
        isReady = false
    }

    /**
     * Runs on CameraX single-threaded analyzer executor.
     * Entire session + reusable buffer lifecycle is guarded by `lock` to prevent UAF on release().
     */
    fun analyzeFrame(imageProxy: ImageProxy, isFrontCamera: Boolean): FrameAnalysisResult? {
        return synchronized(lock) {
            val sess = session ?: return null
            val now = SystemClock.elapsedRealtime()
            if (lastFrameTimestamp > 0L) {
                val dt = (now - lastFrameTimestamp).coerceAtLeast(1L)
                val instFps = 1000f / dt
                smoothedFps = if (smoothedFps == 0f) instFps else (smoothedFps * 0.85f + instFps * 0.15f)
            }
            lastFrameTimestamp = now

            val rawW = imageProxy.width
            val rawH = imageProxy.height
            val rotDeg = imageProxy.imageInfo.rotationDegrees
            val isRotated = (rotDeg == 90 || rotDeg == 270)
            val uprightW = if (isRotated) rawH else rawW
            val uprightH = if (isRotated) rawW else rawH

            // CameraX rotationDegrees is CW rotation needed to stand image upright.
            // InspireFace HF_CAMERA_ROTATION_* uses the inverse convention (90 <-> 270).
            val isfRotation = when (rotDeg) {
                90 -> InspireFace.CAMERA_ROTATION_270
                180 -> InspireFace.CAMERA_ROTATION_180
                270 -> InspireFace.CAMERA_ROTATION_90
                else -> InspireFace.CAMERA_ROTATION_0
            }

            val nv21 = imageProxyToNv21(imageProxy)
            var stream: ImageStream? = null

            try {
                stream = InspireFace.CreateImageStreamFromByteBuffer(
                    nv21,
                    rawW,
                    rawH,
                    InspireFace.STREAM_YUV_NV21,
                    isfRotation
                )
                val imgStream = stream ?: return null

                val t0 = SystemClock.elapsedRealtimeNanos()
                val multi = InspireFace.ExecuteFaceTrack(sess, imgStream)
                val trackMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f

                val count = if (multi == null) {
                    0
                } else {
                    minOf(
                        multi.detectedNum,
                        multi.rects?.size ?: 0,
                        multi.trackIds?.size ?: 0,
                        multi.tokens?.size ?: 0,
                        multi.detConfidence?.size ?: 0
                    ).coerceAtLeast(0)
                }
                val currentIdxVer = store.indexVersion()
                val threshold = store.similarityThreshold
                val hasPack = store.activeMeta() != null
                var extractMs: Float? = null

                // First pass: ensure TrackMemory entries exist & build priority extraction queue
                val memories = ArrayList<TrackMemory>(count)
                val extractCandidates = ArrayList<Int>(count)
                for (i in 0 until count) {
                    val tid = multi.trackIds[i]
                    val mem = trackCache.getOrPut(tid) { TrackMemory() }
                    mem.lastSeenAt = now

                    if (mem.indexVersion != currentIdxVer || mem.thresholdUsed != threshold) {
                        mem.match = null
                        mem.bestRawCosine = null
                        mem.hasChecked = false
                        mem.lastExtractAt = 0L
                        mem.indexVersion = currentIdxVer
                        mem.thresholdUsed = threshold
                    }
                    memories.add(mem)

                    val elapsed = now - mem.lastExtractAt
                    val due = hasPack && multi.tokens[i] != null && (
                        !mem.hasChecked ||
                            (mem.match == null && elapsed >= UNMATCHED_RETRY_MS) ||
                            (mem.match != null && elapsed >= MATCHED_REFRESH_MS)
                        )
                    if (due) extractCandidates.add(i)
                }

                // Prioritize brand-new unchecked faces first, then unmatched retries, then largest faces
                extractCandidates.sortWith(
                    compareBy<Int>(
                        { if (!memories[it].hasChecked) 0 else if (memories[it].match == null) 1 else 2 },
                        { -(multi.rects[it].width * multi.rects[it].height) }
                    )
                )

                var extractedCount = 0
                for (idx in extractCandidates) {
                    if (extractedCount >= MAX_EXTRACTS_PER_FRAME) break
                    val token = multi.tokens[idx] ?: continue
                    val mem = memories[idx]

                    val te0 = SystemClock.elapsedRealtimeNanos()
                    val feature = InspireFace.ExtractFaceFeature(sess, imgStream, token)
                    val dtMs = (SystemClock.elapsedRealtimeNanos() - te0) / 1_000_000f
                    extractMs = (extractMs ?: 0f) + dtMs
                    mem.lastExtractAt = now
                    extractedCount++

                    if (feature?.data != null) {
                        val (found, rawCos) = store.searchWithScore(feature.data, threshold)
                        mem.bestRawCosine = rawCos
                        mem.hasChecked = true
                        if (found != null) {
                            // Keep the better-confidence match for the same person
                            val prev = mem.match
                            if (prev == null || prev.entity.entityId != found.entity.entityId || found.cosine >= prev.cosine) {
                                mem.match = found
                            }
                        }
                    }
                }

                val trackedList = ArrayList<TrackedFace>(count)
                for (i in 0 until count) {
                    val r = multi.rects[i]
                    val tid = multi.trackIds[i]
                    val detConf = multi.detConfidence[i]
                    val mem = memories[i]

                    // InspireFace returns rects in the ORIGINAL unrotated raw buffer (rawW x rawH).
                    // Normalize by rawW/rawH first, then apply CameraX CW rotationDegrees to upright coords.
                    val invRawW = 1f / rawW.coerceAtLeast(1)
                    val invRawH = 1f / rawH.coerceAtLeast(1)
                    val nx1 = (r.x * invRawW).coerceIn(0f, 1f)
                    val ny1 = (r.y * invRawH).coerceIn(0f, 1f)
                    val nx2 = ((r.x + r.width) * invRawW).coerceIn(0f, 1f)
                    val ny2 = ((r.y + r.height) * invRawH).coerceIn(0f, 1f)

                    var left: Float
                    val top: Float
                    var right: Float
                    val bottom: Float
                    when (rotDeg) {
                        90 -> {
                            left = (1f - ny2).coerceIn(0f, 1f)
                            top = nx1
                            right = (1f - ny1).coerceIn(0f, 1f)
                            bottom = nx2
                        }
                        180 -> {
                            left = (1f - nx2).coerceIn(0f, 1f)
                            top = (1f - ny2).coerceIn(0f, 1f)
                            right = (1f - nx1).coerceIn(0f, 1f)
                            bottom = (1f - ny1).coerceIn(0f, 1f)
                        }
                        270 -> {
                            left = ny1
                            top = (1f - nx2).coerceIn(0f, 1f)
                            right = ny2
                            bottom = (1f - nx1).coerceIn(0f, 1f)
                        }
                        else -> {
                            left = nx1
                            top = ny1
                            right = nx2
                            bottom = ny2
                        }
                    }

                    if (isFrontCamera) {
                        val nl = 1f - right
                        val nr = 1f - left
                        left = nl
                        right = nr
                    }

                    trackedList.add(
                        TrackedFace(
                            trackId = tid,
                            rect = NormalizedRect(left, top, right, bottom),
                            detConfidence = detConf,
                            match = mem.match,
                            isAnalyzing = hasPack && mem.match == null && !mem.hasChecked,
                            hasChecked = mem.hasChecked,
                            bestRawCosine = mem.bestRawCosine
                        )
                    )
                }

                // Prune expired tracks
                val it = trackCache.entries.iterator()
                while (it.hasNext()) {
                    if (now - it.next().value.lastSeenAt > TRACK_EXPIRE_MS) {
                        it.remove()
                    }
                }

                FrameAnalysisResult(
                    faces = trackedList,
                    frameWidth = uprightW,
                    frameHeight = uprightH,
                    rotationDegrees = rotDeg,
                    trackLatencyMs = trackMs,
                    extractLatencyMs = extractMs,
                    fps = smoothedFps
                )
            } finally {
                stream?.let { runCatching { InspireFace.ReleaseImageStream(it) } }
            }
        }
    }

    /**
     * Converts CameraX YUV_420_888 ImageProxy to tight NV21 byte array, reusing buffer.
     */
    private fun imageProxyToNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = ySize / 2
        val required = ySize + uvSize
        if (nv21Buffer.size != required) {
            nv21Buffer = ByteArray(required)
        }
        val out = nv21Buffer

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dst = 0
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.position(0)
            yBuf.get(out, 0, ySize)
            dst = ySize
        } else {
            for (row in 0 until height) {
                val rowStart = row * yRowStride
                if (yPixelStride == 1) {
                    yBuf.position(rowStart)
                    yBuf.get(out, dst, width)
                    dst += width
                } else {
                    for (col in 0 until width) {
                        out[dst++] = yBuf.get(rowStart + col * yPixelStride)
                    }
                }
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val halfH = height / 2
        val halfW = width / 2

        // Fast bulk row-copy path: avoids 700k+ per-byte JNI ByteBuffer.get() calls on 1440x1080+ frames
        val vRowNeeded = (halfW - 1) * vPixelStride + 1
        val uRowNeeded = (halfW - 1) * uPixelStride + 1
        if (vRowBuffer.size < vRowNeeded) vRowBuffer = ByteArray(vRowNeeded)
        if (uRowBuffer.size < uRowNeeded) uRowBuffer = ByteArray(uRowNeeded)
        val vRow = vRowBuffer
        val uRow = uRowBuffer

        for (row in 0 until halfH) {
            vBuf.position(row * vRowStride)
            vBuf.get(vRow, 0, vRowNeeded)
            uBuf.position(row * uRowStride)
            uBuf.get(uRow, 0, uRowNeeded)
            var vIdx = 0
            var uIdx = 0
            for (col in 0 until halfW) {
                out[dst++] = vRow[vIdx]
                out[dst++] = uRow[uIdx]
                vIdx += vPixelStride
                uIdx += uPixelStride
            }
        }

        return out
    }
}

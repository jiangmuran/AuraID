package com.auraid.app.engine

import com.auraid.app.data.MatchResult

/** What the engine currently believes about one tracked face, and when to check it again. */
internal class TrackMemory {
    var match: MatchResult? = null
        private set
    var bestRawCosine: Float? = null
        private set
    var hasChecked: Boolean = false
        private set
    var lastSeenAt: Long = 0L

    private var lastExtractAt: Long = 0L
    private var failedRechecks: Int = 0
    private var indexVersion: Long = -1L
    private var thresholdUsed: Float = -1f

    /**
     * Order in which due faces compete for the per-frame extraction budget, lowest first. A matched face is due only
     * every few seconds; behind the constant retries of unmatched faces it would never get its turn in a crowd.
     */
    val checkPriority: Int
        get() = when {
            !hasChecked -> 0
            match != null -> 1
            else -> 2
        }

    /** False for an unmatched face, and for a matched one whose latest re-check failed. */
    private val isSettled: Boolean
        get() = match != null && failedRechecks == 0

    /** Forgets the result when the library or the threshold changed. */
    fun invalidateIfChanged(indexVersion: Long, threshold: Float) {
        if (this.indexVersion == indexVersion && thresholdUsed == threshold) return
        match = null
        bestRawCosine = null
        hasChecked = false
        lastExtractAt = 0L
        failedRechecks = 0
        this.indexVersion = indexVersion
        thresholdUsed = threshold
    }

    fun needsExtract(now: Long): Boolean =
        !hasChecked || now - lastExtractAt >= if (isSettled) MATCHED_REFRESH_MS else UNMATCHED_RETRY_MS

    /** [searched] is null when the SDK returned no feature, which says nothing about who the face is. */
    fun record(now: Long, searched: Pair<MatchResult?, Float>?) {
        lastExtractAt = now
        val (found, rawCosine) = searched ?: return
        bestRawCosine = rawCosine
        hasChecked = true
        if (found != null) {
            // Keep the better-confidence match for the same person
            val prev = match
            if (prev == null || prev.entity.entityId != found.entity.entityId || found.cosine >= prev.cosine) {
                match = found
            }
            failedRechecks = 0
        } else if (match != null && ++failedRechecks >= MAX_FAILED_RECHECKS) {
            match = null
            failedRechecks = 0
        }
    }

    private companion object {
        const val UNMATCHED_RETRY_MS = 260L
        const val MATCHED_REFRESH_MS = 5_000L

        /** Tolerates a turned head or a blurred frame, but not a different person on the same track. */
        const val MAX_FAILED_RECHECKS = 3
    }
}

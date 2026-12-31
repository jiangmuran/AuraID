package com.auraid.app.engine

import com.auraid.app.data.FaceEntity
import com.auraid.app.data.MatchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMemoryTest {
    private val alice = match("1", "Alice")
    private val bob = match("2", "Bob")

    private val track = TrackMemory()
    private var checks = 0

    private fun match(id: String, name: String, cosine: Float = 0.7f) =
        MatchResult(FaceEntity(id, name, null, null, emptyMap(), null, null), cosine, confidencePct = 90f)

    /** Runs the track at 30 fps; [whoIsSeen] gives the search result at each time, null meaning below threshold. */
    private fun play(fromMs: Long, untilMs: Long, onFrame: () -> Unit = {}, whoIsSeen: (Long) -> MatchResult?) {
        for (now in START + fromMs until START + untilMs step 33) {
            if (track.needsExtract(now)) {
                checks++
                track.record(now, whoIsSeen(now - START) to 0.3f)
            }
            onFrame()
        }
    }

    @Test
    fun identityIsDroppedOnceTheFaceStopsMatching() {
        play(0, 1_000) { alice }
        assertEquals("Alice", track.match?.entity?.displayName)

        // Someone who is not in the library takes over the same track id.
        play(1_000, 6_000) { null }

        assertNull(track.match)
        assertTrue(track.hasChecked)
    }

    @Test
    fun oneBadFrameDoesNotDropTheIdentity() {
        play(0, 1_000) { alice }

        var missed = false
        play(1_000, 12_000, onFrame = { assertEquals("Alice", track.match?.entity?.displayName) }) {
            if (missed) alice else null.also { missed = true }
        }

        assertTrue("the bad frame was never checked", missed)
    }

    @Test
    fun missesFarApartDoNotAddUp() {
        play(0, 1_000) { alice }

        // Every scheduled re-check misses once and then succeeds on the retry.
        var lastWasMiss = false
        play(1_000, 40_000, onFrame = { assertEquals("Alice", track.match?.entity?.displayName) }) {
            lastWasMiss = !lastWasMiss
            if (lastWasMiss) null else alice
        }
    }

    @Test
    fun aDifferentPersonReplacesTheIdentityAtTheNextCheck() {
        play(0, 1_000) { alice }
        play(1_000, 5_500) { bob }

        assertEquals("Bob", track.match?.entity?.displayName)
    }

    @Test
    fun aWeakerMatchOfTheSamePersonKeepsTheBestScore() {
        play(0, 1_000) { alice }
        play(1_000, 5_500) { match("1", "Alice", cosine = 0.5f) }

        assertEquals(0.7f, track.match!!.cosine, 0f)
    }

    @Test
    fun aSteadyMatchIsOnlyCheckedEveryFiveSeconds() {
        play(0, 14_000) { alice }

        assertEquals(3, checks)
    }

    /** In a crowd the constant retries of unmatched faces must not keep a wrong identity from being re-checked. */
    @Test
    fun recheckingAMatchGoesBeforeRetryingUnmatchedFaces() {
        val new = TrackMemory()
        val matched = TrackMemory().apply { record(START, alice to 0.7f) }
        val unmatched = TrackMemory().apply { record(START, null to 0.3f) }

        assertEquals(listOf(new, matched, unmatched), listOf(unmatched, matched, new).sortedBy { it.checkPriority })
    }

    @Test
    fun missingFeatureKeepsTheCurrentIdentity() {
        play(0, 1_000) { alice }

        repeat(10) { track.record(START + 6_000 + it * 300L, null) }

        assertEquals("Alice", track.match?.entity?.displayName)
    }

    private companion object {
        const val START = 100_000L
    }
}

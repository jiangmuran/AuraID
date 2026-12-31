package com.auraid.app.data

import android.app.Application
import com.auraid.app.data.TestPacks.Person
import com.auraid.app.data.TestPacks.axis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FacePackStoreTest {
    private val alice = Person("1", "Alice", axis(0))
    private val bob = Person("2", "Bob", axis(1))
    private val cara = Person("3", "Cara", axis(2))

    private lateinit var store: FacePackStore

    @Before
    fun setUp() {
        store = FacePackStore(RuntimeEnvironment.getApplication())
    }

    private fun recognize(face: FloatArray) = store.search(face)?.entity?.displayName

    @Test
    fun patchThatOnlyEditsTextKeepsThePersonRecognizable() {
        store.importFacePackBytes(TestPacks.pack(1, alice, bob))

        store.applyPatchBytes(
            TestPacks.patch(from = 1, to = 2, entities = listOf(Person("1", "Alice Lin", null)), embeddingCount = 2)
        )

        assertEquals("Alice Lin", recognize(axis(0)))
        assertEquals("Bob", recognize(axis(1)))
    }

    @Test
    fun patchAddsAndRemovesPeople() {
        store.importFacePackBytes(TestPacks.pack(1, alice, bob))

        store.applyPatchBytes(
            TestPacks.patch(
                from = 1, to = 2,
                entities = listOf(cara), newVectors = listOf(cara), deletedIds = listOf("2"),
                embeddingCount = 2
            )
        )

        assertEquals("Alice", recognize(axis(0)))
        assertNull(recognize(axis(1)))
        assertEquals("Cara", recognize(axis(2)))
    }

    /** Packs patched by earlier app versions may already have lost vectors; they must not look up to date. */
    @Test
    fun patchIsRolledBackWhenThePackIsMissingVectors() {
        store.importFacePackBytes(TestPacks.pack(1, alice, Person("2", "Bob", null)))

        assertThrows(IllegalArgumentException::class.java) {
            store.applyPatchBytes(
                TestPacks.patch(from = 1, to = 2, entities = listOf(Person("1", "Alice Lin", null)), embeddingCount = 2)
            )
        }

        assertEquals(1, store.listInstalledPacks().single().revision)
        assertEquals("Alice", recognize(axis(0)))
    }
}

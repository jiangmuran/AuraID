package com.auraid.app.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds `.facepack` / `.facepatch` bytes in the format produced by the Python toolchain. */
internal object TestPacks {
    const val PACK_ID = "test_pack"
    private const val DIM = 512

    /** A person whose [vector] is null has a row in `entities` but no face vector. */
    class Person(val id: String, val name: String, val vector: FloatArray?)

    /** Unit vector along one axis: cosine 1 with itself, 0 with every other axis. */
    fun axis(i: Int) = FloatArray(DIM).also { it[i] = 1f }

    /** Unit vector whose cosine with [axis] 0 is exactly [cosine]. */
    fun atCosine(cosine: Float) = FloatArray(DIM).also {
        it[0] = cosine
        it[1] = kotlin.math.sqrt(1f - cosine * cosine)
    }

    fun pack(revision: Int, vararg people: Person, threshold: String = "0.48"): ByteArray {
        val file = File.createTempFile("auraid", ".facepack")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE pack_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE entities (entity_id TEXT PRIMARY KEY, display_name TEXT NOT NULL, subtitle TEXT, " +
                "status_text TEXT, fields_json TEXT NOT NULL, avatar_webp BLOB, content_hash TEXT NOT NULL, updated_at TEXT)"
        )
        db.execSQL(
            "CREATE TABLE embeddings (embedding_id TEXT PRIMARY KEY, entity_id TEXT NOT NULL, vector BLOB NOT NULL, " +
                "quality REAL NOT NULL, source_hash TEXT NOT NULL, created_at TEXT, " +
                "FOREIGN KEY (entity_id) REFERENCES entities(entity_id) ON DELETE CASCADE)"
        )
        val meta = mapOf(
            "pack_id" to PACK_ID,
            "model_id" to "inspireface:Pikachu:4.0",
            "embedding_dim" to "$DIM",
            "revision" to "$revision",
            "recommended_threshold" to threshold
        )
        meta.forEach { (k, v) ->
            db.insertOrThrow("pack_meta", null, ContentValues().apply { put("key", k); put("value", v) })
        }
        people.forEach { p ->
            db.insertOrThrow("entities", null, ContentValues().apply {
                put("entity_id", p.id)
                put("display_name", p.name)
                put("fields_json", "{}")
                put("content_hash", p.name)
            })
            p.vector?.let { vec ->
                db.insertOrThrow("embeddings", null, ContentValues().apply {
                    put("embedding_id", "${p.id}:primary")
                    put("entity_id", p.id)
                    put("vector", littleEndian(vec))
                    put("quality", 0.9)
                    put("source_hash", p.id)
                })
            }
        }
        db.close()
        return file.readBytes().also { file.delete() }
    }

    /**
     * Like the real toolchain, only [newVectors] carries face vectors: someone whose text changed
     * but whose photo did not appears in [entities] alone.
     */
    fun patch(
        from: Int,
        to: Int,
        entities: List<Person> = emptyList(),
        newVectors: List<Person> = emptyList(),
        deletedIds: List<String> = emptyList(),
        embeddingCount: Int
    ): ByteArray = JSONObject()
        .put("format", "facepatch/1")
        .put("pack_id", PACK_ID)
        .put("model_id", "inspireface:Pikachu:4.0")
        .put("from_revision", from)
        .put("to_revision", to)
        .put("meta_updates", JSONObject().put("revision", "$to").put("embedding_count", "$embeddingCount"))
        .put("delete_entity_ids", JSONArray(deletedIds))
        .put("delete_embedding_ids", JSONArray())
        .put("upsert_entities", JSONArray(entities.map {
            JSONObject()
                .put("entity_id", it.id)
                .put("display_name", it.name)
                .put("subtitle", JSONObject.NULL)
                .put("status_text", JSONObject.NULL)
                .put("fields_json", "{}")
                .put("avatar_webp_b64", JSONObject.NULL)
                .put("content_hash", it.name)
                .put("updated_at", JSONObject.NULL)
        }))
        .put("upsert_embeddings", JSONArray(newVectors.map {
            JSONObject()
                .put("embedding_id", "${it.id}:primary")
                .put("entity_id", it.id)
                .put("vector_f32_b64", Base64.encodeToString(littleEndian(it.vector!!), Base64.NO_WRAP))
                .put("quality", 0.9)
                .put("source_hash", it.id)
                .put("created_at", JSONObject.NULL)
        }))
        .toString()
        .toByteArray()

    private fun littleEndian(v: FloatArray): ByteArray =
        ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putFloat(it) } }.array()
}

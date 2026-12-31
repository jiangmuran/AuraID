package com.auraid.app.data

import org.json.JSONArray
import org.json.JSONObject

data class FieldSpec(
    val key: String,
    val label: String,
    val kind: String? = null
)

data class SectionSpec(
    val title: String,
    val fields: List<FieldSpec>
)

data class SchemaDef(
    val primaryLabel: String,
    val secondaryLabel: String?,
    val highlightFields: List<FieldSpec>,
    val summaryFields: List<FieldSpec>,
    val sections: List<SectionSpec>
) {
    companion object {
        fun parse(jsonStr: String?): SchemaDef {
            if (jsonStr.isNullOrBlank()) return defaultSchema()
            return try {
                val obj = JSONObject(jsonStr)
                SchemaDef(
                    primaryLabel = obj.optString("primary_label", "name"),
                    secondaryLabel = obj.optString("secondary_label").takeIf { it.isNotBlank() },
                    highlightFields = parseFields(obj.optJSONArray("highlight_fields")),
                    summaryFields = parseFields(obj.optJSONArray("summary_fields")),
                    sections = parseSections(obj.optJSONArray("sections"))
                )
            } catch (_: Exception) {
                defaultSchema()
            }
        }

        private fun parseFields(arr: JSONArray?): List<FieldSpec> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val key = o.optString("key")
                    val label = o.optString("label", key)
                    if (key.isNotBlank()) {
                        add(FieldSpec(key, label, o.optString("kind").takeIf { it.isNotBlank() }))
                    }
                }
            }
        }

        private fun parseSections(arr: JSONArray?): List<SectionSpec> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("title", "详细信息")
                    add(SectionSpec(title, parseFields(o.optJSONArray("fields"))))
                }
            }
        }

        fun defaultSchema() = SchemaDef(
            primaryLabel = "name",
            secondaryLabel = null,
            highlightFields = emptyList(),
            summaryFields = emptyList(),
            sections = emptyList()
        )
    }
}

data class PackMeta(
    val packId: String,
    val packName: String,
    val description: String,
    val revision: Int,
    val modelId: String,
    val embeddingDim: Int,
    val recommendedThreshold: Float,
    val builtAt: String,
    val entityCount: Int,
    val embeddingCount: Int,
    val filePath: String,
    val fileSizeBytes: Long,
    val schemaDef: SchemaDef
)

data class FaceEntity(
    val entityId: String,
    val displayName: String,
    val subtitle: String?,
    val statusText: String?,
    val fields: Map<String, String>,
    val avatarBytes: ByteArray?,
    val updatedAt: String?
) {
    fun fieldValue(key: String): String? = fields[key]?.takeIf { it.isNotBlank() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceEntity) return false
        return entityId == other.entityId &&
            displayName == other.displayName &&
            updatedAt == other.updatedAt &&
            fields == other.fields
    }

    override fun hashCode(): Int {
        var result = entityId.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + (updatedAt?.hashCode() ?: 0)
        return result
    }
}

data class MatchResult(
    val entity: FaceEntity,
    val cosine: Float,
    val confidencePct: Float
)

data class ImportOutcome(
    val kind: String, // "facepack" or "facepatch"
    val message: String,
    val packMeta: PackMeta
)

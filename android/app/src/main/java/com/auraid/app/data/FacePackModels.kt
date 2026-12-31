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

data class ActionSpec(
    val id: String,
    val label: String,
    val icon: String = "insights",
    val endpoint: String,
    val autoFetch: Boolean = false,
    val cacheTtlSec: Int = 180
)

data class EntityTypeSchema(
    val typeKey: String,
    val label: String,
    val accentColorHex: String?,
    val summaryFields: List<FieldSpec>,
    val sections: List<SectionSpec>,
    val actions: List<ActionSpec>
)

data class ResolvedEntitySchema(
    val typeLabel: String?,
    val accentColorHex: String?,
    val secondaryLabel: String?,
    val summaryFields: List<FieldSpec>,
    val sections: List<SectionSpec>,
    val actions: List<ActionSpec>
)

data class SchemaDef(
    val primaryLabel: String,
    val secondaryLabel: String?,
    val highlightFields: List<FieldSpec>,
    val summaryFields: List<FieldSpec>,
    val sections: List<SectionSpec>,
    val actions: List<ActionSpec> = emptyList(),
    val entityTypes: Map<String, EntityTypeSchema> = emptyMap()
) {
    fun resolveFor(entity: FaceEntity): ResolvedEntitySchema {
        val et = entity.entityType
        val typed = et?.let { entityTypes[it] }
        return if (typed != null) {
            ResolvedEntitySchema(
                typeLabel = typed.label,
                accentColorHex = typed.accentColorHex,
                secondaryLabel = secondaryLabel,
                summaryFields = typed.summaryFields.ifEmpty { summaryFields },
                sections = typed.sections.ifEmpty { sections },
                actions = typed.actions.ifEmpty { actions }
            )
        } else {
            ResolvedEntitySchema(
                typeLabel = null,
                accentColorHex = null,
                secondaryLabel = secondaryLabel,
                summaryFields = summaryFields,
                sections = sections,
                actions = actions
            )
        }
    }

    companion object {
        fun parse(jsonStr: String?): SchemaDef {
            if (jsonStr.isNullOrBlank()) return defaultSchema()
            return try {
                val obj = JSONObject(jsonStr)
                val typesMap = LinkedHashMap<String, EntityTypeSchema>()
                val typesObj = obj.optJSONObject("entity_types")
                if (typesObj != null) {
                    val keys = typesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val tObj = typesObj.optJSONObject(k) ?: continue
                        typesMap[k] = EntityTypeSchema(
                            typeKey = k,
                            label = tObj.optString("label", k),
                            accentColorHex = tObj.optString("accent_color").takeIf { it.isNotBlank() },
                            summaryFields = parseFields(tObj.optJSONArray("summary_fields")),
                            sections = parseSections(tObj.optJSONArray("sections")),
                            actions = parseActions(tObj.optJSONArray("actions"))
                        )
                    }
                }
                SchemaDef(
                    primaryLabel = obj.optString("primary_label", "name"),
                    secondaryLabel = obj.optString("secondary_label").takeIf { it.isNotBlank() },
                    highlightFields = parseFields(obj.optJSONArray("highlight_fields")),
                    summaryFields = parseFields(obj.optJSONArray("summary_fields")),
                    sections = parseSections(obj.optJSONArray("sections")),
                    actions = parseActions(obj.optJSONArray("actions")),
                    entityTypes = typesMap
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

        private fun parseActions(arr: JSONArray?): List<ActionSpec> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val endpoint = o.optString("endpoint")
                    if (id.isNotBlank() && endpoint.isNotBlank()) {
                        add(
                            ActionSpec(
                                id = id,
                                label = o.optString("label", id),
                                icon = o.optString("icon", "insights"),
                                endpoint = endpoint,
                                autoFetch = o.optBoolean("auto_fetch", false),
                                cacheTtlSec = o.optInt("cache_ttl_sec", 180)
                            )
                        )
                    }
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
    val entityType: String?
        get() = fields["entity_type"]?.takeIf { it.isNotBlank() }

    val rawId: String
        get() = fields["raw_id"]?.takeIf { it.isNotBlank() }
            ?: entityId.removePrefix("stu:").removePrefix("tch:")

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
    val kind: String,
    val message: String,
    val packMeta: PackMeta
)

// --- Universal Action Response Protocol (action-response/1) ---

data class ActionMetric(
    val label: String,
    val value: String,
    val tone: String = "neutral" // neutral | positive | warning | danger | accent
)

sealed class ActionBlock {
    abstract val title: String

    data class KeyValues(
        override val title: String,
        val items: List<Pair<String, String>>
    ) : ActionBlock()

    data class Table(
        override val title: String,
        val columns: List<String>,
        val rows: List<List<String>>
    ) : ActionBlock()

    data class Timeline(
        override val title: String,
        val events: List<TimelineEvent>
    ) : ActionBlock()
}

data class TimelineEvent(
    val date: String,
    val title: String,
    val detail: String?,
    val tone: String = "neutral"
)

data class ActionResponse(
    val ok: Boolean,
    val actionId: String,
    val title: String,
    val subtitle: String?,
    val fetchedAt: String,
    val metrics: List<ActionMetric>,
    val blocks: List<ActionBlock>,
    val error: String? = null
) {
    companion object {
        fun parse(jsonStr: String): ActionResponse {
            val obj = JSONObject(jsonStr)
            val metrics = buildList {
                val arr = obj.optJSONArray("metrics") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    add(
                        ActionMetric(
                            label = m.optString("label"),
                            value = m.optString("value"),
                            tone = m.optString("tone", "neutral")
                        )
                    )
                }
            }
            val blocks = buildList {
                val arr = obj.optJSONArray("blocks") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val b = arr.optJSONObject(i) ?: continue
                    val title = b.optString("title")
                    when (b.optString("type")) {
                        "key_values" -> {
                            val itemsArr = b.optJSONArray("items")
                            val items = buildList {
                                if (itemsArr != null) {
                                    for (j in 0 until itemsArr.length()) {
                                        val it = itemsArr.optJSONObject(j) ?: continue
                                        add(it.optString("label") to it.optString("value"))
                                    }
                                }
                            }
                            if (items.isNotEmpty()) add(ActionBlock.KeyValues(title, items))
                        }
                        "table" -> {
                            val colsArr = b.optJSONArray("columns")
                            val cols = buildList {
                                if (colsArr != null) {
                                    for (j in 0 until colsArr.length()) add(colsArr.optString(j))
                                }
                            }
                            val rowsArr = b.optJSONArray("rows")
                            val rows = buildList {
                                if (rowsArr != null) {
                                    for (j in 0 until rowsArr.length()) {
                                        val r = rowsArr.optJSONArray(j) ?: continue
                                        add(buildList {
                                            for (k in 0 until r.length()) add(r.optString(k))
                                        })
                                    }
                                }
                            }
                            if (rows.isNotEmpty()) add(ActionBlock.Table(title, cols, rows))
                        }
                        "timeline" -> {
                            val evArr = b.optJSONArray("events")
                            val events = buildList {
                                if (evArr != null) {
                                    for (j in 0 until evArr.length()) {
                                        val ev = evArr.optJSONObject(j) ?: continue
                                        add(
                                            TimelineEvent(
                                                date = ev.optString("date"),
                                                title = ev.optString("title"),
                                                detail = ev.optString("detail").takeIf { it.isNotBlank() && it != "null" },
                                                tone = ev.optString("tone", "neutral")
                                            )
                                        )
                                    }
                                }
                            }
                            if (events.isNotEmpty()) add(ActionBlock.Timeline(title, events))
                        }
                    }
                }
            }
            return ActionResponse(
                ok = obj.optBoolean("ok", false),
                actionId = obj.optString("action_id"),
                title = obj.optString("title"),
                subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                fetchedAt = obj.optString("fetched_at"),
                metrics = metrics,
                blocks = blocks,
                error = obj.optString("error").takeIf { it.isNotBlank() && it != "null" }
            )
        }
    }
}

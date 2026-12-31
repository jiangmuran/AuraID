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
    val tagKeys: List<String>,
    val summaryFields: List<FieldSpec>,
    val sections: List<SectionSpec>,
    val actions: List<ActionSpec>
)

data class ResolvedEntitySchema(
    val typeLabel: String?,
    val accentColorHex: String?,
    val secondaryLabel: String?,
    val tagKeys: List<String>,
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
                tagKeys = typed.tagKeys,
                summaryFields = typed.summaryFields.ifEmpty { summaryFields },
                sections = typed.sections.ifEmpty { sections },
                actions = typed.actions.ifEmpty { actions }
            )
        } else {
            ResolvedEntitySchema(
                typeLabel = null,
                accentColorHex = null,
                secondaryLabel = secondaryLabel,
                tagKeys = highlightFields.map { it.key },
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
                        val tKeys = buildList {
                            val arr = tObj.optJSONArray("tag_keys")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                                }
                            }
                        }
                        typesMap[k] = EntityTypeSchema(
                            typeKey = k,
                            label = tObj.optString("label", k),
                            accentColorHex = tObj.optString("accent_color").takeIf { it.isNotBlank() },
                            tagKeys = tKeys,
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

    /** Industry-neutral raw identifier: uses explicit raw_id or strips generic `<type>:` prefix. */
    val rawId: String
        get() {
            val explicit = fields["raw_id"]?.takeIf { it.isNotBlank() }
            if (explicit != null) return explicit
            val colon = entityId.indexOf(':')
            return if (colon >= 0 && colon < entityId.lastIndex) entityId.substring(colon + 1) else entityId
        }

    val refCode: String?
        get() = fields["ref_code"]?.takeIf { it.isNotBlank() }

    /** Pre-normalized tags from `.facepack` ("tag1|tag2|tag3"). */
    val normalizedTags: List<String>
        get() = fields["tags"]
            ?.split("|")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    fun fieldValue(key: String): String? = fields[key]?.takeIf { it.isNotBlank() }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceEntity) return false
        return entityId == other.entityId &&
            displayName == other.displayName &&
            subtitle == other.subtitle &&
            statusText == other.statusText &&
            updatedAt == other.updatedAt &&
            fields == other.fields &&
            avatarBytes.contentEquals(other.avatarBytes)
    }

    override fun hashCode(): Int {
        var result = entityId.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + (subtitle?.hashCode() ?: 0)
        result = 31 * result + (statusText?.hashCode() ?: 0)
        result = 31 * result + (updatedAt?.hashCode() ?: 0)
        result = 31 * result + fields.hashCode()
        result = 31 * result + (avatarBytes?.contentHashCode() ?: 0)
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

// --- Unified AuraID v2 Response Protocol (`aura-response/2`, backward-compatible with `action-response/1`) ---

data class ActionMetric(
    val label: String,
    val value: String,
    val tone: String = "neutral"
)

data class ActionProgressItem(
    val label: String,
    val detail: String?,
    val ratio: Float,
    val tone: String = "accent"
)

sealed class ActionBlock {
    abstract val title: String

    data class Metrics(
        override val title: String,
        val items: List<ActionMetric>
    ) : ActionBlock()

    data class Progress(
        override val title: String,
        val items: List<ActionProgressItem>
    ) : ActionBlock()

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

    data class Notice(
        override val title: String,
        val body: String,
        val tone: String = "info"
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
    val blocks: List<ActionBlock>,
    val error: String? = null
) {
    companion object {
        fun parse(jsonStr: String): ActionResponse {
            val root = JSONObject(jsonStr)
            val isV2 = root.optString("schema") == "aura-response/2"
            val ok = root.optBoolean("ok", false)

            if (isV2) {
                val source = root.optJSONObject("source")
                val fetchedAt = source?.optString("fetched_at") ?: ""
                val errObj = root.optJSONObject("error")
                val errMsg = errObj?.optString("message")?.takeIf { it.isNotBlank() && it != "null" }
                val data = root.optJSONObject("data")
                val blocks = parseBlocks(data?.optJSONArray("blocks"))
                return ActionResponse(
                    ok = ok,
                    actionId = data?.optString("action_id") ?: "",
                    title = data?.optString("title") ?: "",
                    subtitle = data?.optString("subtitle")?.takeIf { it.isNotBlank() && it != "null" },
                    fetchedAt = fetchedAt,
                    blocks = blocks,
                    error = errMsg
                )
            }

            // Backward compatibility with action-response/1
            val blocks = ArrayList<ActionBlock>()
            val topMetrics = parseMetrics(root.optJSONArray("metrics"))
            if (topMetrics.isNotEmpty()) {
                blocks.add(ActionBlock.Metrics("", topMetrics))
            }
            blocks.addAll(parseBlocks(root.optJSONArray("blocks")))
            return ActionResponse(
                ok = ok,
                actionId = root.optString("action_id"),
                title = root.optString("title"),
                subtitle = root.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                fetchedAt = root.optString("fetched_at"),
                blocks = blocks,
                error = root.optString("error").takeIf { it.isNotBlank() && it != "null" }
            )
        }

        private fun parseMetrics(arr: JSONArray?): List<ActionMetric> {
            if (arr == null) return emptyList()
            return buildList {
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
        }

        private fun parseBlocks(arr: JSONArray?): List<ActionBlock> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val b = arr.optJSONObject(i) ?: continue
                    val title = b.optString("title")
                    when (b.optString("type")) {
                        "metrics" -> {
                            val items = parseMetrics(b.optJSONArray("items"))
                            if (items.isNotEmpty()) add(ActionBlock.Metrics(title, items))
                        }
                        "progress" -> {
                            val pArr = b.optJSONArray("items")
                            val items = buildList {
                                if (pArr != null) {
                                    for (j in 0 until pArr.length()) {
                                        val p = pArr.optJSONObject(j) ?: continue
                                        val rawRatio = p.optDouble("ratio", 0.0)
                                        val safeRatio = if (rawRatio.isFinite()) rawRatio.toFloat().coerceIn(0f, 1f) else 0f
                                        add(
                                            ActionProgressItem(
                                                label = p.optString("label"),
                                                detail = p.optString("detail").takeIf { it.isNotBlank() && it != "null" },
                                                ratio = safeRatio,
                                                tone = p.optString("tone", "accent")
                                            )
                                        )
                                    }
                                }
                            }
                            if (items.isNotEmpty()) add(ActionBlock.Progress(title, items))
                        }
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
                        "notice" -> {
                            val body = b.optString("body")
                            if (body.isNotBlank()) {
                                add(
                                    ActionBlock.Notice(
                                        title = title.ifBlank { "提示" },
                                        body = body,
                                        tone = b.optString("tone", "info")
                                    )
                                )
                            }
                        }
                        // Unknown future block types are gracefully ignored for forward compatibility
                    }
                }
            }
        }
    }
}

package com.auraid.app.ui.camera

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auraid.app.data.ActionResponse
import com.auraid.app.data.ActionSpec
import com.auraid.app.data.FaceEntity
import com.auraid.app.data.FieldSpec
import com.auraid.app.data.MatchResult
import com.auraid.app.data.ResolvedEntitySchema
import com.auraid.app.data.SchemaDef
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.TabularNumStyle
import kotlin.math.roundToInt

/**
 * Reusable crisp squircle portrait renderer from WebP/JPEG bytes.
 */
@Composable
fun EntityPortrait(
    avatarBytes: ByteArray?,
    size: Dp,
    cornerRadius: Dp = 16.dp,
    borderColor: Color = AppleColors.HairlineBorder,
    modifier: Modifier = Modifier
) {
    val bitmap = remember(avatarBytes) {
        if (avatarBytes != null && avatarBytes.isNotEmpty()) {
            runCatching { BitmapFactory.decodeByteArray(avatarBytes, 0, avatarBytes.size) }.getOrNull()
        } else null
    }
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(AppleColors.SurfaceSecondary)
            .border(0.75.dp, borderColor, shape),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Person,
                contentDescription = null,
                tint = AppleColors.LabelTertiary,
                modifier = Modifier.size(size * 0.48f)
            )
        }
    }
}

/**
 * Apple iOS frosted glass bottom sheet showing recognized identity.
 * Smoothly expands from a compact 2x4 Bento overview to full inset-grouped metadata sections.
 */
@Composable
fun LiveIdentitySheet(
    match: MatchResult,
    visibleMatches: List<MatchResult>,
    schema: SchemaDef,
    expanded: Boolean,
    activeActionId: String?,
    actionLoading: Boolean,
    actionResponse: ActionResponse?,
    actionError: String?,
    onRunAction: (FaceEntity, ActionSpec, Boolean) -> Unit,
    onToggleExpand: () -> Unit,
    onSelectMatch: (MatchResult) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val entity = match.entity
    val resolved = remember(entity, schema) { schema.resolveFor(entity) }
    val accent = remember(resolved.accentColorHex, entity.entityType) {
        parseAccentColor(resolved.accentColorHex, entity.entityType)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(AppleShapes.Sheet)
            .background(AppleColors.SurfaceGlass)
            .border(
                width = 0.6.dp,
                color = AppleColors.HairlineBorder,
                shape = AppleShapes.Sheet
            )
            .pointerInput(expanded) {
                detectVerticalDragGestures { _, dragAmount ->
                    if (dragAmount < -18f && !expanded) onToggleExpand()
                    else if (dragAmount > 22f && expanded) onToggleExpand()
                }
            }
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            )
            .navigationBarsPadding()
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        // Subtle Apple sheet grabber
        Box(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .width(36.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.24f))
                .clickable { onToggleExpand() }
        )

        // Multi-face quick portrait selector (squircle portraits, zero capsules)
        if (visibleMatches.size > 1) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                visibleMatches.forEach { item ->
                    val active = item.entity.entityId == entity.entityId
                    Row(
                        modifier = Modifier
                            .clip(AppleShapes.Control)
                            .background(
                                if (active) AppleColors.SurfaceSecondary
                                else Color.White.copy(alpha = 0.06f)
                            )
                            .border(
                                width = if (active) 1.dp else 0.5.dp,
                                color = if (active) AppleColors.SystemGreen.copy(alpha = 0.7f)
                                else AppleColors.HairlineBorder,
                                shape = AppleShapes.Control
                            )
                            .clickable { onSelectMatch(item) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        EntityPortrait(
                            avatarBytes = item.entity.avatarBytes,
                            size = 28.dp,
                            cornerRadius = 8.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = item.entity.displayName,
                            color = AppleColors.LabelPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Header row: portrait + name/status + expand/close controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleExpand() },
            verticalAlignment = Alignment.CenterVertically
        ) {
            EntityPortrait(
                avatarBytes = entity.avatarBytes,
                size = 62.dp,
                cornerRadius = 16.dp,
                borderColor = accent.copy(alpha = 0.55f)
            )

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entity.displayName,
                    color = AppleColors.LabelPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.4).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = entity.fieldValue(resolved.secondaryLabel ?: "passport_name")
                    ?.takeIf { !it.equals(entity.displayName, ignoreCase = true) }
                    ?: entity.subtitle
                if (!sub.isNullOrBlank()) {
                    Text(
                        text = sub,
                        color = AppleColors.LabelSecondary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val statusLine = listOfNotNull(
                        resolved.typeLabel,
                        entity.statusText,
                        "匹配 ${match.confidencePct.roundToInt()}%"
                    ).joinToString(" · ")
                    Text(
                        text = statusLine,
                        color = accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        style = TabularNumStyle
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Expand / collapse squircle button
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(AppleShapes.Control)
                    .background(Color.White.copy(alpha = 0.10f))
                    .clickable { onToggleExpand() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                    contentDescription = if (expanded) "收起" else "展开全部信息",
                    tint = AppleColors.LabelPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(AppleShapes.Control)
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = AppleColors.LabelSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Summary 2-column Apple Bento Grid (type-aware: student vs teacher)
        val summaryPairs = remember(entity, resolved) {
            resolveSummaryPairs(entity, resolved)
        }
        BentoSummaryGrid(pairs = summaryPairs)

        // Live Action Bar & Online Query Results (exams, attendance, schedule, teacher classes)
        if (resolved.actions.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = if (expanded) 340.dp else 230.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                ActionModeSection(
                    actions = resolved.actions,
                    activeActionId = activeActionId,
                    loading = actionLoading,
                    response = actionResponse,
                    error = actionError,
                    onRunAction = { spec, force -> onRunAction(entity, spec, force) }
                )
            }
        }

        // Expanded full sections (iOS Inset Grouped List)
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            ),
            exit = fadeOut() + shrinkVertically()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 14.dp)
            ) {
                EntityFullSections(entity = entity, schema = schema)
                Spacer(modifier = Modifier.height(10.dp))
            }
        }

        if (!expanded) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "上滑或轻点查看全部档案信息",
                color = AppleColors.LabelTertiary,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .clickable { onToggleExpand() }
                    .padding(vertical = 2.dp)
            )
        }
    }
}

@Composable
fun BentoSummaryGrid(pairs: List<Pair<String, String>>) {
    val rows = pairs.chunked(2)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowItems.forEach { (label, value) ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(AppleShapes.Tile)
                            .background(Color.White.copy(alpha = 0.065f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.08f), AppleShapes.Tile)
                            .padding(horizontal = 11.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = label,
                            color = AppleColors.LabelSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = value,
                            color = AppleColors.LabelPrimary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularNumStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (rowItems.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * Renders EVERY section declared in schema_def plus any extra fields in fields_json
 * in Apple iOS Inset Grouped List style.
 */
@Composable
fun EntityFullSections(
    entity: FaceEntity,
    schema: SchemaDef
) {
    val resolved = remember(entity, schema) { schema.resolveFor(entity) }
    val sectionsData = remember(entity, resolved) {
        val list = ArrayList<Pair<String, List<Pair<String, String>>>>()
        val seen = HashSet<String>()

        resolved.sections.forEach { sec ->
            val items = sec.fields.mapNotNull { spec ->
                val v = entity.fieldValue(spec.key)
                if (v != null) {
                    seen.add(spec.key)
                    spec.label to v
                } else null
            }
            if (items.isNotEmpty()) {
                list.add(sec.title to items)
            }
        }

        // Catch-all for any unmapped raw keys so literally ALL information is visible
        val skipDerived = setOf(
            "entity_type", "raw_id", "id",
            "course_display", "agency_display", "study_time_display", "period_display",
            "tuition_display", "tuition_fee_fmt", "dormitory_fee_fmt", "other_fees_fmt",
            "discount_fmt", "total_fee_fmt", "net_fee_fmt", "unpaid_fee_fmt",
            "payment_status_display", "room_display", "birthday_date",
            "arrival_date_fmt", "departure_date_fmt", "is_aa_display"
        )
        val extras = entity.fields.entries
            .filter { (k, v) -> k !in seen && k !in skipDerived && v.isNotBlank() }
            .map { (k, v) -> k to v }
        if (extras.isNotEmpty()) {
            list.add("其他原始字段" to extras)
        }
        list
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        sectionsData.forEach { (title, items) ->
            Column {
                Text(
                    text = title,
                    color = AppleColors.LabelSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 6.dp, bottom = 6.dp)
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(AppleShapes.Card)
                        .background(AppleColors.SurfaceElevated)
                        .border(0.5.dp, Color.White.copy(alpha = 0.08f), AppleShapes.Card)
                ) {
                    items.forEachIndexed { idx, (label, value) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = label,
                                color = AppleColors.LabelSecondary,
                                fontSize = 14.sp,
                                modifier = Modifier.width(104.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = value,
                                color = AppleColors.LabelPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                style = TabularNumStyle,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (idx < items.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 14.dp),
                                thickness = 0.5.dp,
                                color = AppleColors.Separator
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun resolveSummaryPairs(entity: FaceEntity, resolved: ResolvedEntitySchema): List<Pair<String, String>> {
    val specs: List<FieldSpec> = if (resolved.summaryFields.isNotEmpty()) {
        resolved.summaryFields
    } else {
        entity.fields.keys.take(8).map { FieldSpec(it, it) }
    }
    return specs.map { spec ->
        val value = entity.fieldValue(spec.key) ?: "—"
        spec.label to value
    }
}

fun parseAccentColor(hex: String?, entityType: String?): Color {
    if (!hex.isNullOrBlank()) {
        runCatching {
            return Color(android.graphics.Color.parseColor(hex))
        }
    }
    return when (entityType?.lowercase()) {
        "teacher" -> AppleColors.SystemBlue
        else -> AppleColors.SystemGreen
    }
}

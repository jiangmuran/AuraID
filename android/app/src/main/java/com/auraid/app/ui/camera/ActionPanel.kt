package com.auraid.app.ui.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.School
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auraid.app.data.ActionBlock
import com.auraid.app.data.ActionResponse
import com.auraid.app.data.ActionSpec
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.TabularNumStyle

/**
 * Apple-style horizontal Action Bar (squircle buttons, ZERO capsules) + live Action response renderer.
 */
@Composable
fun ActionModeSection(
    actions: List<ActionSpec>,
    activeActionId: String?,
    loading: Boolean,
    response: ActionResponse?,
    error: String?,
    onRunAction: (ActionSpec, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    if (actions.isEmpty()) return

    Column(modifier = modifier.fillMaxWidth()) {
        // Horizontal row of crisp squircle action buttons
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            actions.forEach { action ->
                val isActive = action.id == activeActionId
                val isThisLoading = isActive && loading
                Row(
                    modifier = Modifier
                        .clip(AppleShapes.Control)
                        .background(
                            if (isActive) AppleColors.SystemBlue.copy(alpha = 0.22f)
                            else Color.White.copy(alpha = 0.08f)
                        )
                        .border(
                            width = if (isActive) 0.8.dp else 0.5.dp,
                            color = if (isActive) AppleColors.SystemBlue.copy(alpha = 0.75f)
                            else AppleColors.HairlineBorder,
                            shape = AppleShapes.Control
                        )
                        .clickable { onRunAction(action, isActive && response != null) }
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isThisLoading) {
                        CircularProgressIndicator(
                            color = AppleColors.SystemBlue,
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(14.dp)
                        )
                    } else {
                        Icon(
                            imageVector = actionIcon(action.icon),
                            contentDescription = null,
                            tint = if (isActive) AppleColors.SystemBlue else AppleColors.LabelPrimary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = action.label,
                        color = if (isActive) Color.White else AppleColors.LabelPrimary,
                        fontSize = 13.sp,
                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium
                    )
                }
            }
        }

        // Error card
        AnimatedVisibility(
            visible = error != null && !loading,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            if (error != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(AppleShapes.Tile)
                        .background(AppleColors.SystemRed.copy(alpha = 0.14f))
                        .border(0.5.dp, AppleColors.SystemRed.copy(alpha = 0.45f), AppleShapes.Tile)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = error,
                        color = AppleColors.LabelPrimary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.weight(1f)
                    )
                    val cur = actions.firstOrNull { it.id == activeActionId }
                    if (cur != null) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "重试",
                            tint = AppleColors.SystemBlue,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { onRunAction(cur, true) }
                        )
                    }
                }
            }
        }

        // Structured Action Response (action-response/1)
        AnimatedVisibility(
            visible = response != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
            if (response != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Header + refresh
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = response.title,
                                color = AppleColors.LabelPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (!response.subtitle.isNullOrBlank()) {
                                Text(
                                    text = response.subtitle,
                                    color = AppleColors.LabelTertiary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        val cur = actions.firstOrNull { it.id == activeActionId }
                        if (cur != null) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(AppleShapes.Control)
                                    .background(Color.White.copy(alpha = 0.08f))
                                    .clickable { onRunAction(cur, true) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "刷新",
                                    tint = AppleColors.LabelSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }

                    // KPI Metric Tiles
                    if (response.metrics.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            response.metrics.take(4).forEach { m ->
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(AppleShapes.Tile)
                                        .background(Color.White.copy(alpha = 0.07f))
                                        .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Tile)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        text = m.label,
                                        color = AppleColors.LabelSecondary,
                                        fontSize = 10.5.sp,
                                        maxLines = 1
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = m.value,
                                        color = toneColor(m.tone),
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        style = TabularNumStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // Blocks (key_values, table, timeline)
                    response.blocks.forEach { block ->
                        when (block) {
                            is ActionBlock.KeyValues -> ActionKeyValuesBlockView(block)
                            is ActionBlock.Table -> ActionTableBlockView(block)
                            is ActionBlock.Timeline -> ActionTimelineBlockView(block)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionKeyValuesBlockView(block: ActionBlock.KeyValues) {
    Column {
        if (block.title.isNotBlank()) {
            Text(
                text = block.title,
                color = AppleColors.LabelSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 4.dp, bottom = 5.dp)
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(AppleShapes.Card)
                .background(AppleColors.SurfaceElevated)
                .border(0.5.dp, Color.White.copy(alpha = 0.08f), AppleShapes.Card)
        ) {
            block.items.forEachIndexed { idx, (label, value) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = label,
                        color = AppleColors.LabelSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.width(104.dp)
                    )
                    Text(
                        text = value,
                        color = AppleColors.LabelPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        style = TabularNumStyle,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (idx < block.items.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 13.dp),
                        thickness = 0.5.dp,
                        color = AppleColors.Separator
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionTableBlockView(block: ActionBlock.Table) {
    Column {
        if (block.title.isNotBlank()) {
            Text(
                text = block.title,
                color = AppleColors.LabelSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 4.dp, bottom = 5.dp)
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(AppleShapes.Card)
                .background(AppleColors.SurfaceElevated)
                .border(0.5.dp, Color.White.copy(alpha = 0.08f), AppleShapes.Card)
        ) {
            if (block.columns.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.White.copy(alpha = 0.05f))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    block.columns.forEachIndexed { idx, col ->
                        Text(
                            text = col,
                            color = AppleColors.LabelSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier.weight(if (idx == 2) 1.5f else 1f)
                        )
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = AppleColors.Separator)
            }
            block.rows.forEachIndexed { rIdx, row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    row.forEachIndexed { cIdx, cell ->
                        Text(
                            text = cell,
                            color = if (cIdx == 0) AppleColors.SystemBlue else AppleColors.LabelPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (cIdx == 0) FontWeight.SemiBold else FontWeight.Normal,
                            style = TabularNumStyle,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(if (cIdx == 2) 1.5f else 1f)
                        )
                    }
                }
                if (rIdx < block.rows.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 10.dp),
                        thickness = 0.5.dp,
                        color = AppleColors.Separator
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionTimelineBlockView(block: ActionBlock.Timeline) {
    Column {
        if (block.title.isNotBlank()) {
            Text(
                text = block.title,
                color = AppleColors.LabelSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 4.dp, bottom = 5.dp)
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(AppleShapes.Card)
                .background(AppleColors.SurfaceElevated)
                .border(0.5.dp, Color.White.copy(alpha = 0.08f), AppleShapes.Card)
        ) {
            block.events.forEachIndexed { idx, ev ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(toneColor(ev.tone))
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = ev.date,
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.sp,
                        style = TabularNumStyle,
                        modifier = Modifier.width(84.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ev.title,
                            color = AppleColors.LabelPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        if (!ev.detail.isNullOrBlank()) {
                            Text(
                                text = ev.detail,
                                color = AppleColors.LabelSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                    }
                }
                if (idx < block.events.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 30.dp),
                        thickness = 0.5.dp,
                        color = AppleColors.Separator
                    )
                }
            }
        }
    }
}

private fun actionIcon(name: String): ImageVector = when (name.lowercase()) {
    "grade", "exam", "score" -> Icons.Rounded.School
    "calendar", "attendance" -> Icons.Rounded.CalendarMonth
    "schedule", "timetable" -> Icons.Rounded.Schedule
    "groups", "teacher", "students" -> Icons.Rounded.Groups
    else -> Icons.Rounded.AutoAwesome
}

private fun toneColor(tone: String): Color = when (tone.lowercase()) {
    "positive" -> AppleColors.SystemGreen
    "warning" -> AppleColors.SystemOrange
    "danger" -> AppleColors.SystemRed
    "accent" -> AppleColors.SystemBlue
    else -> AppleColors.LabelPrimary
}

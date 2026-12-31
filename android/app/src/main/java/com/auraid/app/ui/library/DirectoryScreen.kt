package com.auraid.app.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBackIos
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auraid.app.data.ActionResponse
import com.auraid.app.data.ActionSpec
import com.auraid.app.data.FaceEntity
import com.auraid.app.data.SchemaDef
import com.auraid.app.ui.camera.ActionModeSection
import com.auraid.app.ui.camera.EntityFullSections
import com.auraid.app.ui.camera.EntityPortrait
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.TabularNumStyle

/**
 * Apple Contacts-inspired searchable roster for browsing any imported .facepack.
 */
@Composable
fun DirectoryScreen(
    packName: String,
    entities: List<FaceEntity>,
    schema: SchemaDef,
    selectedEntity: FaceEntity?,
    activeActionId: String?,
    actionLoading: Boolean,
    actionResponse: ActionResponse?,
    actionError: String?,
    onRunAction: (FaceEntity, ActionSpec, Boolean) -> Unit,
    onSelectEntity: (FaceEntity?) -> Unit,
    onBack: () -> Unit
) {
    if (selectedEntity != null) {
        DirectoryDetailView(
            entity = selectedEntity,
            schema = schema,
            activeActionId = activeActionId,
            actionLoading = actionLoading,
            actionResponse = actionResponse,
            actionError = actionError,
            onRunAction = onRunAction,
            onBack = { onSelectEntity(null) }
        )
        return
    }

    var query by remember { mutableStateOf("") }
    val filtered = remember(entities, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) entities
        else entities.filter { e ->
            e.displayName.lowercase().contains(q) ||
                e.entityId.lowercase().contains(q) ||
                (e.subtitle?.lowercase()?.contains(q) == true) ||
                e.fields.values.any { it.lowercase().contains(q) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppleColors.GroupedBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .clip(AppleShapes.Control)
                    .clickable { onBack() }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBackIos,
                    contentDescription = "返回",
                    tint = AppleColors.SystemBlue,
                    modifier = Modifier.size(18.dp)
                )
                Text(text = "特征库", color = AppleColors.SystemBlue, fontSize = 16.sp)
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "$packName (${filtered.size})",
                color = AppleColors.LabelPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                style = TabularNumStyle
            )
            Spacer(modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(64.dp))
        }

        // Apple search bar (clean squircle, NOT pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(AppleShapes.Control)
                .background(AppleColors.SurfaceElevated)
                .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = AppleColors.LabelSecondary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索姓名、ID、国籍、课程、中介…",
                        color = AppleColors.LabelTertiary,
                        fontSize = 14.sp
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = AppleColors.LabelPrimary, fontSize = 14.sp),
                    cursorBrush = SolidColor(AppleColors.SystemBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "清空",
                    tint = AppleColors.LabelSecondary,
                    modifier = Modifier
                        .size(18.dp)
                        .clickable { query = "" }
                )
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(AppleShapes.Card)
                .background(AppleColors.SurfaceElevated)
        ) {
            itemsIndexed(filtered, key = { _, item -> item.entityId }) { idx, entity ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectEntity(entity) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    EntityPortrait(
                        avatarBytes = entity.avatarBytes,
                        size = 44.dp,
                        cornerRadius = 11.dp
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entity.displayName,
                            color = AppleColors.LabelPrimary,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val info = listOfNotNull(
                            "ID ${entity.entityId}",
                            entity.fieldValue("nationality"),
                            entity.fieldValue("course_display") ?: entity.fieldValue("course_name"),
                            entity.statusText
                        ).joinToString(" · ")
                        Text(
                            text = info,
                            color = AppleColors.LabelSecondary,
                            fontSize = 12.sp,
                            style = TabularNumStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = AppleColors.LabelTertiary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                if (idx < filtered.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 70.dp),
                        thickness = 0.5.dp,
                        color = AppleColors.Separator
                    )
                }
            }
        }
    }
}

@Composable
private fun DirectoryDetailView(
    entity: FaceEntity,
    schema: SchemaDef,
    activeActionId: String?,
    actionLoading: Boolean,
    actionResponse: ActionResponse?,
    actionError: String?,
    onRunAction: (FaceEntity, ActionSpec, Boolean) -> Unit,
    onBack: () -> Unit
) {
    val resolved = remember(entity, schema) { schema.resolveFor(entity) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppleColors.GroupedBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .clip(AppleShapes.Control)
                    .clickable { onBack() }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBackIos,
                    contentDescription = "返回",
                    tint = AppleColors.SystemBlue,
                    modifier = Modifier.size(18.dp)
                )
                Text(text = "名录", color = AppleColors.SystemBlue, fontSize = 16.sp)
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "人员档案",
                color = AppleColors.LabelPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(64.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                EntityPortrait(
                    avatarBytes = entity.avatarBytes,
                    size = 96.dp,
                    cornerRadius = 24.dp
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = entity.displayName,
                    color = AppleColors.LabelPrimary,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (!entity.subtitle.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = entity.subtitle,
                        color = AppleColors.LabelSecondary,
                        fontSize = 14.sp
                    )
                }
            }

            if (resolved.actions.isNotEmpty()) {
                ActionModeSection(
                    actions = resolved.actions,
                    activeActionId = activeActionId,
                    loading = actionLoading,
                    response = actionResponse,
                    error = actionError,
                    onRunAction = { spec, force -> onRunAction(entity, spec, force) }
                )
            }

            EntityFullSections(entity = entity, schema = schema)
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

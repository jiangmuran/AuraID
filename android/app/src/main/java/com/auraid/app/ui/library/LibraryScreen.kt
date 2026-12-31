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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBackIos
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.PeopleOutline
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auraid.app.data.PackMeta
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.TabularNumStyle
import com.auraid.app.viewmodel.AuraUiState
import java.util.Locale

/**
 * Pure Apple iOS Settings / Files inset-grouped interface for managing universal
 * .facepack libraries, applying .facepatch incremental updates, and static OTA sync.
 */
@Composable
fun LibraryScreen(
    ui: AuraUiState,
    onBack: () -> Unit,
    onImportFile: () -> Unit,
    onSyncOta: (String) -> Unit,
    onSaveAndSyncWorker: (String, String) -> Unit,
    onSaveWorkerConfig: (String, String) -> Unit,
    onToggleAutoAction: (Boolean) -> Unit,
    onSelectAutoSyncInterval: (Int) -> Unit,
    onActivatePack: (String) -> Unit,
    onDeletePack: (String) -> Unit,
    onOpenDirectory: () -> Unit,
    onThresholdChange: (Float) -> Unit,
    onToggleDiagnostics: (Boolean) -> Unit,
    onSelectFaceHoldSeconds: (Int) -> Unit
) {
    var otaInput by remember(ui.otaUrl) { mutableStateOf(ui.otaUrl) }
    var workerUrlInput by remember(ui.workerBaseUrl) { mutableStateOf(ui.workerBaseUrl) }
    var workerKeyInput by remember(ui.workerApiKey) { mutableStateOf(ui.workerApiKey) }
    var showKey by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppleColors.GroupedBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Apple Navigation Bar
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
                Text(
                    text = "相机",
                    color = AppleColors.SystemBlue,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Normal
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "特征库与同步",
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
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            // Section 1: Active Feature Library
            AppleSection(title = "当前激活特征库") {
                val active = ui.activePack
                if (active == null) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "尚未导入特征库",
                            color = AppleColors.LabelPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "导入任意通用 .facepack 文件即可开始离线实时识别。",
                            color = AppleColors.LabelSecondary,
                            fontSize = 13.sp
                        )
                    }
                } else {
                    ActivePackCard(meta = active)
                    AppleSeparator()
                    AppleActionRow(
                        icon = Icons.Rounded.PeopleOutline,
                        iconBg = AppleColors.SystemBlue,
                        title = "浏览人员名录",
                        trailingText = "${active.entityCount} 人",
                        onClick = onOpenDirectory
                    )
                }
            }

            // Section 2: Remote Gateway (Action Mode + Scheduled Authenticated Sync)
            AppleSection(title = "远程网关 · Action 实时查询与定时同步") {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "远程网关地址 (Gateway URL)",
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SurfaceSecondary)
                            .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (workerUrlInput.isEmpty()) {
                            Text(
                                text = "https://api.example.com",
                                color = AppleColors.LabelTertiary,
                                fontSize = 13.5.sp
                            )
                        }
                        BasicTextField(
                            value = workerUrlInput,
                            onValueChange = { workerUrlInput = it },
                            singleLine = true,
                            textStyle = TextStyle(color = AppleColors.LabelPrimary, fontSize = 13.5.sp),
                            cursorBrush = SolidColor(AppleColors.SystemBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "访问密钥 (HMAC-SHA256)",
                            color = AppleColors.LabelSecondary,
                            fontSize = 12.sp
                        )
                        Text(
                            text = if (showKey) "隐藏" else "显示",
                            color = AppleColors.SystemBlue,
                            fontSize = 12.sp,
                            modifier = Modifier.clickable { showKey = !showKey }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SurfaceSecondary)
                            .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        if (workerKeyInput.isEmpty()) {
                            Text(
                                text = "CLIENT_API_KEY",
                                color = AppleColors.LabelTertiary,
                                fontSize = 13.5.sp
                            )
                        }
                        BasicTextField(
                            value = workerKeyInput,
                            onValueChange = { workerKeyInput = it },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password
                            ),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = TextStyle(color = AppleColors.LabelPrimary, fontSize = 13.5.sp),
                            cursorBrush = SolidColor(AppleColors.SystemBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(AppleShapes.Control)
                                .background(AppleColors.SurfaceSecondary)
                                .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                                .clickable { onSaveWorkerConfig(workerUrlInput, workerKeyInput) }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "仅保存配置",
                                color = AppleColors.LabelPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1.4f)
                                .clip(AppleShapes.Control)
                                .background(AppleColors.SystemBlue)
                                .clickable { onSaveAndSyncWorker(workerUrlInput, workerKeyInput) }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "保存并从网关同步",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                AppleSeparator()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "识别后自动查询 (Auto Action)",
                            color = AppleColors.LabelPrimary,
                            fontSize = 15.sp
                        )
                        Text(
                            text = "锁定人脸后自动通过远程网关拉取实时扩展信息",
                            color = AppleColors.LabelSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = ui.autoActionEnabled,
                        onCheckedChange = onToggleAutoAction,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppleColors.SystemGreen,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = AppleColors.SurfaceSecondary
                        )
                    )
                }
                AppleSeparator()
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    Text(
                        text = "定时检查特征库更新",
                        color = AppleColors.LabelPrimary,
                        fontSize = 15.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val intervals = listOf(0 to "手动", 1 to "1小时", 6 to "6小时", 24 to "24小时")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        intervals.forEach { (hrs, lbl) ->
                            val selected = ui.autoSyncIntervalHours == hrs
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(AppleShapes.Control)
                                    .background(if (selected) AppleColors.SystemBlue else AppleColors.SurfaceSecondary)
                                    .clickable { onSelectAutoSyncInterval(hrs) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = lbl,
                                    color = if (selected) Color.White else AppleColors.LabelSecondary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }
            }

            // Section 3: Local File Import & Static Manifest Sync
            AppleSection(title = "本地导入与静态源同步") {
                AppleActionRow(
                    icon = Icons.Rounded.FileUpload,
                    iconBg = AppleColors.SystemBlue,
                    title = "导入特征库或补丁 (.facepack / .facepatch)",
                    subtitle = "自动识别全量 SQLite 特征库与增量差分补丁",
                    onClick = onImportFile
                )
                AppleSeparator()
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(AppleColors.SystemGreen),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "在线差分同步 (静态 manifest.json)",
                                color = AppleColors.LabelPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "仅拉取增量 .facepatch，跨版本自动回退全量包",
                                color = AppleColors.LabelSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SurfaceSecondary)
                            .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                            .padding(horizontal = 12.dp, vertical = 11.dp)
                    ) {
                        if (otaInput.isEmpty()) {
                            Text(
                                text = "https://your-server/facepacks/manifest.json",
                                color = AppleColors.LabelTertiary,
                                fontSize = 14.sp
                            )
                        }
                        BasicTextField(
                            value = otaInput,
                            onValueChange = { otaInput = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = AppleColors.LabelPrimary,
                                fontSize = 14.sp
                            ),
                            cursorBrush = SolidColor(AppleColors.SystemBlue),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SystemBlue)
                            .clickable { onSyncOta(otaInput) }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Update,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "检查并同步更新",
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }

            // Section 3: Installed Packs
            if (ui.installedPacks.isNotEmpty()) {
                AppleSection(title = "已安装的特征库 (${ui.installedPacks.size})") {
                    ui.installedPacks.forEachIndexed { idx, pack ->
                        val isActive = pack.packId == ui.activePack?.packId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { if (!isActive) onActivatePack(pack.packId) }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pack.packName,
                                    color = AppleColors.LabelPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "v${pack.revision} · ${pack.entityCount} 人 · ${formatMb(pack.fileSizeBytes)}",
                                    color = AppleColors.LabelSecondary,
                                    fontSize = 12.sp,
                                    style = TabularNumStyle
                                )
                            }
                            if (isActive) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "当前使用",
                                    tint = AppleColors.SystemBlue,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                            }
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.White.copy(alpha = 0.06f))
                                    .clickable { onDeletePack(pack.packId) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "删除",
                                    tint = AppleColors.SystemRed,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        if (idx < ui.installedPacks.lastIndex) AppleSeparator()
                    }
                }
            }

            // Section 4: Recognition Tuning
            AppleSection(title = "识别引擎参数 (InspireFace Pikachu)") {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "余弦匹配阈值",
                            color = AppleColors.LabelPrimary,
                            fontSize = 15.sp
                        )
                        Text(
                            text = String.format(Locale.US, "%.2f", ui.threshold),
                            color = AppleColors.SystemBlue,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularNumStyle
                        )
                    }
                    Slider(
                        value = ui.threshold,
                        onValueChange = onThresholdChange,
                        valueRange = 0.35f..0.70f,
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = AppleColors.SystemBlue,
                            inactiveTrackColor = AppleColors.SurfaceSecondary
                        )
                    )
                    Text(
                        text = "推荐值 0.48。调高更严格（减少误认），调低更宽松（适合逆光/远距离）。",
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.sp
                    )
                }
                AppleSeparator()
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    Text(
                        text = "人脸消失后暂留",
                        color = AppleColors.LabelPrimary,
                        fontSize = 15.sp
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "人物移出镜头后保留识别框、标签与底部档案，方便继续点击查看",
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(9.dp))
                    val holdOptions = listOf(0 to "关闭", 3 to "3秒", 5 to "5秒", 10 to "10秒", -1 to "常驻")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        holdOptions.forEach { (sec, lbl) ->
                            val selected = ui.faceHoldSeconds == sec
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(AppleShapes.Control)
                                    .background(if (selected) AppleColors.SystemBlue else AppleColors.SurfaceSecondary)
                                    .clickable { onSelectFaceHoldSeconds(sec) }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = lbl,
                                    color = if (selected) Color.White else AppleColors.LabelSecondary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }
                AppleSeparator()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "显示实时性能遥测",
                            color = AppleColors.LabelPrimary,
                            fontSize = 15.sp
                        )
                        Text(
                            text = "在取景器角落显示帧率与跟踪/提特征耗时",
                            color = AppleColors.LabelSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = ui.showDiagnostics,
                        onCheckedChange = onToggleDiagnostics,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AppleColors.SystemGreen,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = AppleColors.SurfaceSecondary
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ActivePackCard(meta: PackMeta) {
    Column(modifier = Modifier.padding(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = meta.packName,
                color = AppleColors.LabelPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "v${meta.revision}",
                color = AppleColors.SystemGreen,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                style = TabularNumStyle
            )
        }
        if (meta.description.isNotBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = meta.description,
                color = AppleColors.LabelSecondary,
                fontSize = 13.sp
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricTile("总人数", "${meta.entityCount}", Modifier.weight(1f))
            MetricTile("人脸特征", "${meta.embeddingCount}", Modifier.weight(1f))
            MetricTile("库体积", formatMb(meta.fileSizeBytes), Modifier.weight(1f))
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "模型 ${meta.modelId} · 构建于 ${meta.builtAt.take(19).replace("T", " ")}",
            color = AppleColors.LabelTertiary,
            fontSize = 11.5.sp,
            style = TabularNumStyle
        )
    }
}

@Composable
private fun MetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(AppleShapes.Control)
            .background(AppleColors.SurfaceSecondary)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Text(text = label, color = AppleColors.LabelSecondary, fontSize = 11.sp)
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            color = AppleColors.LabelPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            style = TabularNumStyle
        )
    }
}

@Composable
private fun AppleSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column {
        Text(
            text = title,
            color = AppleColors.LabelSecondary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 10.dp, bottom = 7.dp)
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(AppleShapes.Card)
                .background(AppleColors.SurfaceElevated)
                .border(0.5.dp, Color.White.copy(alpha = 0.06f), AppleShapes.Card)
        ) {
            content()
        }
    }
}

@Composable
private fun AppleSeparator() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 14.dp),
        thickness = 0.5.dp,
        color = AppleColors.Separator
    )
}

@Composable
private fun AppleActionRow(
    icon: ImageVector,
    iconBg: Color,
    title: String,
    subtitle: String? = null,
    trailingText: String? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(iconBg),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = AppleColors.LabelPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = AppleColors.LabelSecondary,
                    fontSize = 12.sp
                )
            }
        }
        if (!trailingText.isNullOrBlank()) {
            Text(
                text = trailingText,
                color = AppleColors.LabelSecondary,
                fontSize = 14.sp,
                style = TabularNumStyle
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = AppleColors.LabelTertiary,
            modifier = Modifier.size(20.dp)
        )
    }
}

private fun formatMb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) String.format(Locale.US, "%.1f MB", mb)
    else String.format(Locale.US, "%d KB", bytes / 1024)
}

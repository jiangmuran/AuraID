package com.auraid.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.auraid.app.data.SchemaDef
import com.auraid.app.ui.camera.CameraPreviewView
import com.auraid.app.ui.camera.FaceReticleOverlay
import com.auraid.app.ui.camera.LiveIdentitySheet
import com.auraid.app.ui.library.DirectoryScreen
import com.auraid.app.ui.library.LibraryScreen
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.AuraAppleTheme
import com.auraid.app.ui.theme.TabularNumStyle
import com.auraid.app.viewmodel.ActiveScreen
import com.auraid.app.viewmodel.AuraUiState
import com.auraid.app.viewmodel.AuraViewModel
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val viewModel: AuraViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            AuraAppleTheme {
                AuraRoot(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) {
            viewModel.requestExternalImport(uri)
        }
    }
}

@Composable
private fun AuraRoot(viewModel: AuraViewModel) {
    val ui by viewModel.ui.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importFile(uri)
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Handle Android system back button / edge-swipe back across all in-app screens & sheets
    val canHandleBack = ui.pendingExternalImportUri != null ||
        ui.activeScreen != ActiveScreen.CAMERA ||
        ui.sheetExpanded ||
        ui.selectedMatch != null

    BackHandler(enabled = canHandleBack) {
        when {
            ui.pendingExternalImportUri != null -> {
                viewModel.cancelExternalImport()
            }
            ui.activeScreen == ActiveScreen.DIRECTORY && ui.directoryDetailEntity != null -> {
                viewModel.openDirectoryEntity(null)
            }
            ui.activeScreen == ActiveScreen.DIRECTORY -> {
                viewModel.navigateTo(ActiveScreen.LIBRARY)
            }
            ui.activeScreen == ActiveScreen.LIBRARY -> {
                viewModel.navigateTo(ActiveScreen.CAMERA)
            }
            ui.sheetExpanded -> {
                viewModel.setSheetExpanded(false)
            }
            ui.selectedMatch != null -> {
                viewModel.dismissSelectedMatch()
            }
        }
    }

    // Subtle Apple haptic tick whenever a new person is locked on
    LaunchedEffect(ui.selectedMatch?.entity?.entityId) {
        if (ui.selectedMatch != null) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AnimatedContent(
            targetState = ui.activeScreen,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "screen"
        ) { screen ->
            when (screen) {
                ActiveScreen.CAMERA -> {
                    CameraStage(
                        ui = ui,
                        hasCameraPermission = hasCameraPermission,
                        onRequestCamera = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        onFrame = viewModel::analyzeCameraFrame,
                        onToggleCamera = viewModel::toggleCamera,
                        onToggleTorch = viewModel::toggleTorch,
                        onOpenLibrary = { viewModel.navigateTo(ActiveScreen.LIBRARY) },
                        onImportFile = { filePickerLauncher.launch(arrayOf("*/*")) },
                        onSelectMatch = viewModel::selectFaceMatch,
                        onRunAction = viewModel::runAction,
                        onSetSheetExpanded = viewModel::setSheetExpanded,
                        onDismissSheet = viewModel::dismissSelectedMatch
                    )
                }

                ActiveScreen.LIBRARY -> {
                    LibraryScreen(
                        ui = ui,
                        onBack = { viewModel.navigateTo(ActiveScreen.CAMERA) },
                        onImportFile = { filePickerLauncher.launch(arrayOf("*/*")) },
                        onSyncOta = viewModel::syncOta,
                        onSaveAndSyncWorker = viewModel::syncFromWorker,
                        onSaveWorkerConfig = { u, k ->
                            viewModel.saveWorkerConfig(u, k)
                        },
                        onToggleAutoAction = viewModel::updateAutoAction,
                        onSelectAutoSyncInterval = viewModel::updateAutoSyncInterval,
                        onActivatePack = viewModel::activatePack,
                        onDeletePack = viewModel::deletePack,
                        onOpenDirectory = { viewModel.navigateTo(ActiveScreen.DIRECTORY) },
                        onThresholdChange = viewModel::updateThreshold,
                        onToggleDiagnostics = viewModel::updateShowDiagnostics,
                        onSelectFaceHoldSeconds = viewModel::updateFaceHoldSeconds
                    )
                }

                ActiveScreen.DIRECTORY -> {
                    DirectoryScreen(
                        packName = ui.activePack?.packName ?: "特征库",
                        entities = ui.allEntities,
                        schema = ui.activePack?.schemaDef ?: SchemaDef.defaultSchema(),
                        selectedEntity = ui.directoryDetailEntity,
                        activeActionId = ui.activeActionId,
                        actionLoading = ui.actionLoading,
                        actionResponse = ui.actionResponse,
                        actionError = ui.actionError,
                        onRunAction = viewModel::runAction,
                        onSelectEntity = viewModel::openDirectoryEntity,
                        onBack = { viewModel.navigateTo(ActiveScreen.LIBRARY) }
                    )
                }
            }
        }

        // Apple-style top squircle notification banner (NOT a pill)
        AnimatedVisibility(
            visible = ui.bannerMessage != null,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp)
        ) {
            val msg = ui.bannerMessage ?: ""
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(AppleShapes.Card)
                    .background(AppleColors.SurfaceGlass)
                    .border(
                        width = 0.6.dp,
                        color = if (ui.bannerIsError) AppleColors.SystemRed.copy(alpha = 0.6f)
                        else AppleColors.SystemGreen.copy(alpha = 0.5f),
                        shape = AppleShapes.Card
                    )
                    .clickable { viewModel.clearBanner() }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (ui.bannerIsError) AppleColors.SystemRed else AppleColors.SystemGreen)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = msg,
                    color = AppleColors.LabelPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // External Intent import confirmation modal (prevents silent pack overwrites from untrusted apps)
        AnimatedVisibility(
            visible = ui.pendingExternalImportUri != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            val pendingUri = ui.pendingExternalImportUri
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.62f))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) {},
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .width(300.dp)
                        .clip(AppleShapes.FloatingCard)
                        .background(AppleColors.SurfaceElevated)
                        .border(0.6.dp, AppleColors.HairlineBorder, AppleShapes.FloatingCard)
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "确认导入外部文件",
                        color = AppleColors.LabelPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "即将导入来自外部应用的特征库或补丁文件，若同 pack_id 已存在将会覆盖更新：\n${pendingUri?.lastPathSegment ?: "未知文件"}",
                        color = AppleColors.LabelSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(AppleShapes.Control)
                                .background(AppleColors.SurfaceSecondary)
                                .clickable { viewModel.cancelExternalImport() }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "取消",
                                color = AppleColors.LabelPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(AppleShapes.Control)
                                .background(AppleColors.SystemBlue)
                                .clickable { viewModel.confirmExternalImport() }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "确认导入",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // Busy modal overlay (frosted Apple alert card — consumes all touches)
        AnimatedVisibility(
            visible = ui.busyMessage != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) {},
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .width(260.dp)
                        .clip(AppleShapes.FloatingCard)
                        .background(AppleColors.SurfaceElevated)
                        .border(0.6.dp, AppleColors.HairlineBorder, AppleShapes.FloatingCard)
                        .padding(horizontal = 24.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(
                        color = AppleColors.LabelPrimary,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = ui.busyMessage ?: "",
                        color = AppleColors.LabelPrimary,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraStage(
    ui: AuraUiState,
    hasCameraPermission: Boolean,
    onRequestCamera: () -> Unit,
    onFrame: (androidx.camera.core.ImageProxy) -> Unit,
    onToggleCamera: () -> Unit,
    onToggleTorch: () -> Unit,
    onOpenLibrary: () -> Unit,
    onImportFile: () -> Unit,
    onSelectMatch: (com.auraid.app.data.MatchResult) -> Unit,
    onRunAction: (com.auraid.app.data.FaceEntity, com.auraid.app.data.ActionSpec, Boolean) -> Unit,
    onSetSheetExpanded: (Boolean) -> Unit,
    onDismissSheet: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        var zoomRatio by remember { mutableStateOf(1f) }
        var hasFlashUnit by remember { mutableStateOf(false) }
        if (hasCameraPermission) {
            CameraPreviewView(
                isFrontCamera = ui.isFrontCamera,
                torchEnabled = ui.torchEnabled,
                enabled = ui.activeScreen == ActiveScreen.CAMERA,
                onFrame = onFrame,
                onZoomChanged = { zoomRatio = it },
                onHasFlashChanged = { hasFlashUnit = it },
                modifier = Modifier.fillMaxSize()
            )

            FaceReticleOverlay(
                faces = ui.trackedFaces,
                frameWidth = ui.frameWidth,
                frameHeight = ui.frameHeight,
                schema = ui.activePack?.schemaDef ?: SchemaDef.defaultSchema(),
                selectedEntityId = ui.selectedMatch?.entity?.entityId,
                showDiagnostics = ui.showDiagnostics,
                onSelectMatch = onSelectMatch,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            // Refined Apple permission view
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AppleColors.GroupedBackground)
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(AppleShapes.Card)
                        .background(AppleColors.SurfaceElevated),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoCamera,
                        contentDescription = null,
                        tint = AppleColors.LabelPrimary,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text(
                    text = "需要相机访问权限",
                    color = AppleColors.LabelPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "AuraID 完全在设备本地实时检测和识别人脸，画面不会上传至任何服务器。",
                    color = AppleColors.LabelSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(22.dp))
                Box(
                    modifier = Modifier
                        .clip(AppleShapes.Control)
                        .background(AppleColors.SystemBlue)
                        .clickable { onRequestCamera() }
                        .padding(horizontal = 24.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = "允许访问相机",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Apple Camera Top Bar (subtle gradient scrim + clean typography + squircle controls — NO capsules)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.68f), Color.Transparent)
                    )
                )
                .statusBarsPadding()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onOpenLibrary() }
            ) {
                val active = ui.activePack
                Text(
                    text = active?.packName ?: "AuraID",
                    color = AppleColors.LabelPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.4).sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dotColor = when {
                        ui.engineError != null -> AppleColors.SystemRed
                        !ui.engineReady -> AppleColors.CameraGold
                        active != null -> AppleColors.SystemGreen
                        else -> AppleColors.LabelTertiary
                    }
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val subtitle = when {
                        ui.engineError != null -> ui.engineError
                        !ui.engineReady -> "正在初始化 InspireFace 引擎…"
                        active != null -> "${active.embeddingCount} 人脸特征 · v${active.revision} · 点击管理"
                        else -> "未加载特征库 · 点击导入"
                    }
                    Text(
                        text = subtitle,
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.sp,
                        style = TabularNumStyle
                    )
                }
            }

            // Optional torch toggle on back camera when device has a flash unit
            if (!ui.isFrontCamera && hasFlashUnit) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(AppleShapes.Control)
                        .background(
                            if (ui.torchEnabled) AppleColors.CameraGold.copy(alpha = 0.24f)
                            else AppleColors.SurfaceGlass
                        )
                        .border(
                            width = 0.5.dp,
                            color = if (ui.torchEnabled) AppleColors.CameraGold.copy(alpha = 0.7f)
                            else AppleColors.HairlineBorder,
                            shape = AppleShapes.Control
                        )
                        .clickable { onToggleTorch() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (ui.torchEnabled) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                        contentDescription = "补光灯",
                        tint = if (ui.torchEnabled) AppleColors.CameraGold else AppleColors.LabelPrimary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }

            // Two crisp 40dp Apple squircle buttons
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(AppleShapes.Control)
                    .background(AppleColors.SurfaceGlass)
                    .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                    .clickable { onToggleCamera() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cameraswitch,
                    contentDescription = "切换摄像头",
                    tint = AppleColors.LabelPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(AppleShapes.Control)
                    .background(AppleColors.SurfaceGlass)
                    .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                    .clickable { onOpenLibrary() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.FolderCopy,
                    contentDescription = "特征库与同步",
                    tint = AppleColors.LabelPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Optional minimal telemetry readout (top-left under header)
        if (ui.showDiagnostics && hasCameraPermission) {
            val bestCos = ui.trackedFaces.mapNotNull { it.bestRawCosine }.maxOrNull()
            val diagText = buildString {
                append(String.format(Locale.US, "%.0f FPS · %dx%d r%d° · Track %.1fms", ui.fps, ui.frameWidth, ui.frameHeight, ui.rotationDegrees, ui.trackLatencyMs))
                ui.extractLatencyMs?.let { append(String.format(Locale.US, " · Feat %.1fms", it)) }
                bestCos?.let { append(String.format(Locale.US, " · Best %.2f", it)) }
            }
            Text(
                text = diagText,
                color = AppleColors.LabelSecondary,
                fontSize = 11.sp,
                style = TabularNumStyle,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 66.dp, start = 18.dp)
                    .clip(AppleShapes.Control)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        // Subtle Apple Camera zoom ratio indicator when pinched > 1.05x (squircle, NOT pill)
        if (zoomRatio > 1.05f && hasCameraPermission) {
            Text(
                text = String.format(Locale.US, "%.1f×", zoomRatio),
                color = AppleColors.CameraGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                style = TabularNumStyle,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 66.dp, end = 18.dp)
                    .clip(AppleShapes.Control)
                    .background(AppleColors.SurfaceGlass)
                    .border(0.5.dp, AppleColors.CameraGold.copy(alpha = 0.45f), AppleShapes.Control)
                    .padding(horizontal = 9.dp, vertical = 4.dp)
            )
        }

        // Bottom onboarding card when no library is imported yet
        AnimatedVisibility(
            visible = ui.activePack == null && ui.selectedMatch == null && hasCameraPermission,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 18.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(AppleShapes.FloatingCard)
                    .background(AppleColors.SurfaceGlass)
                    .border(0.6.dp, AppleColors.HairlineBorder, AppleShapes.FloatingCard)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "导入特征库以识别身份",
                        color = AppleColors.LabelPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "已开启实时人脸检测，导入 .facepack 即可匹配完整档案",
                        color = AppleColors.LabelSecondary,
                        fontSize = 12.5.sp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Row(
                    modifier = Modifier
                        .clip(AppleShapes.Control)
                        .background(AppleColors.SystemBlue)
                        .clickable { onImportFile() }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FileUpload,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "导入",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Bottom live identity frosted sheet (Apple spring transition)
        AnimatedVisibility(
            visible = ui.selectedMatch != null,
            enter = fadeIn() + slideInVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            ) { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            val match = ui.selectedMatch
            if (match != null) {
                val visibleMatches = remember(ui.recentMatches, ui.trackedFaces) {
                    if (ui.recentMatches.isNotEmpty()) ui.recentMatches
                    else ui.trackedFaces.mapNotNull { it.match }.distinctBy { it.entity.entityId }
                }
                LiveIdentitySheet(
                    match = match,
                    visibleMatches = visibleMatches,
                    liveEntityIds = ui.liveEntityIds,
                    schema = ui.activePack?.schemaDef ?: SchemaDef.defaultSchema(),
                    expanded = ui.sheetExpanded,
                    activeActionId = ui.activeActionId,
                    actionLoading = ui.actionLoading,
                    actionResponse = ui.actionResponse,
                    actionError = ui.actionError,
                    onRunAction = onRunAction,
                    onSetExpanded = onSetSheetExpanded,
                    onSelectMatch = onSelectMatch,
                    onDismiss = onDismissSheet
                )
            }
        }
    }
}

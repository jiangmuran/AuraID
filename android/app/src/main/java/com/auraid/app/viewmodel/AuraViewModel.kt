package com.auraid.app.viewmodel

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.auraid.app.AuraIDApp
import com.auraid.app.data.FaceEntity
import com.auraid.app.data.MatchResult
import com.auraid.app.data.PackMeta
import com.auraid.app.engine.FrameAnalysisResult
import com.auraid.app.engine.TrackedFace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ActiveScreen {
    CAMERA,
    LIBRARY,
    DIRECTORY
}

data class AuraUiState(
    val engineReady: Boolean = false,
    val engineError: String? = null,
    val isFrontCamera: Boolean = false,
    val torchEnabled: Boolean = false,
    val activeScreen: ActiveScreen = ActiveScreen.CAMERA,
    val activePack: PackMeta? = null,
    val installedPacks: List<PackMeta> = emptyList(),
    val allEntities: List<FaceEntity> = emptyList(),
    val threshold: Float = 0.48f,
    val otaUrl: String = "",
    val showDiagnostics: Boolean = false,
    val trackedFaces: List<TrackedFace> = emptyList(),
    val frameWidth: Int = 480,
    val frameHeight: Int = 640,
    val rotationDegrees: Int = 90,
    val fps: Float = 0f,
    val trackLatencyMs: Float = 0f,
    val extractLatencyMs: Float? = null,
    val selectedMatch: MatchResult? = null,
    val sheetExpanded: Boolean = false,
    val directoryDetailEntity: FaceEntity? = null,
    val busyMessage: String? = null,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
)

class AuraViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AuraIDApp
    private val store = app.store
    private val otaClient = app.otaClient
    private val engine = app.engine

    private val _ui = MutableStateFlow(AuraUiState())
    val ui: StateFlow<AuraUiState> = _ui.asStateFlow()

    @Volatile
    private var lastMatchedAt: Long = 0L

    @Volatile
    private var manuallyPinnedEntityId: String? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val active = runCatching { store.initialize() }.getOrNull()
            val installed = store.listInstalledPacks()
            _ui.update {
                it.copy(
                    activePack = active,
                    installedPacks = installed,
                    allEntities = store.allEntities(),
                    threshold = store.similarityThreshold,
                    otaUrl = store.otaManifestUrl,
                    showDiagnostics = store.showDiagnostics
                )
            }
            val ok = engine.initialize()
            _ui.update {
                it.copy(
                    engineReady = ok,
                    engineError = if (ok) null else engine.initError
                )
            }
        }
    }

    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val front = _ui.value.isFrontCamera
        val result: FrameAnalysisResult = engine.analyzeFrame(imageProxy, front) ?: return
        val now = SystemClock.elapsedRealtime()
        val matchedFaces = result.faces.filter { it.match != null }

        _ui.update { state ->
            var nextSelected = state.selectedMatch
            val pinnedId = manuallyPinnedEntityId

            if (matchedFaces.isNotEmpty()) {
                lastMatchedAt = now
                val pinnedMatch = pinnedId?.let { pid ->
                    matchedFaces.firstOrNull { it.match?.entity?.entityId == pid }?.match
                }
                val currentStillVisible = nextSelected?.let { sel ->
                    matchedFaces.firstOrNull { it.match?.entity?.entityId == sel.entity.entityId }?.match
                }
                nextSelected = pinnedMatch
                    ?: currentStillVisible
                    ?: matchedFaces.maxByOrNull { it.rect.width * it.rect.height }?.match
            } else if (!state.sheetExpanded && pinnedId == null && nextSelected != null) {
                // Keep card calmly visible for 2.2s after face leaves frame so user can read it
                if (now - lastMatchedAt > 2_200L) {
                    nextSelected = null
                }
            }

            state.copy(
                trackedFaces = result.faces,
                frameWidth = result.frameWidth,
                frameHeight = result.frameHeight,
                rotationDegrees = result.rotationDegrees,
                fps = result.fps,
                trackLatencyMs = result.trackLatencyMs,
                extractLatencyMs = result.extractLatencyMs ?: state.extractLatencyMs,
                selectedMatch = nextSelected
            )
        }
    }

    fun toggleCamera() {
        engine.clearTracks()
        manuallyPinnedEntityId = null
        _ui.update {
            it.copy(
                isFrontCamera = !it.isFrontCamera,
                torchEnabled = false,
                trackedFaces = emptyList(),
                selectedMatch = null,
                sheetExpanded = false
            )
        }
    }

    fun toggleTorch() {
        _ui.update { if (it.isFrontCamera) it else it.copy(torchEnabled = !it.torchEnabled) }
    }

    fun selectFaceMatch(match: MatchResult) {
        manuallyPinnedEntityId = match.entity.entityId
        lastMatchedAt = SystemClock.elapsedRealtime()
        _ui.update { it.copy(selectedMatch = match) }
    }

    fun setSheetExpanded(expanded: Boolean) {
        _ui.update { it.copy(sheetExpanded = expanded) }
    }

    fun dismissSelectedMatch() {
        manuallyPinnedEntityId = null
        _ui.update { it.copy(selectedMatch = null, sheetExpanded = false) }
    }

    fun navigateTo(screen: ActiveScreen) {
        _ui.update { it.copy(activeScreen = screen, directoryDetailEntity = null) }
    }

    fun openDirectoryEntity(entity: FaceEntity?) {
        _ui.update { it.copy(directoryDetailEntity = entity) }
    }

    fun updateThreshold(value: Float) {
        store.similarityThreshold = value
        _ui.update { it.copy(threshold = store.similarityThreshold) }
    }

    fun updateShowDiagnostics(show: Boolean) {
        store.showDiagnostics = show
        _ui.update { it.copy(showDiagnostics = show) }
    }

    fun updateOtaUrl(url: String) {
        store.otaManifestUrl = url
        _ui.update { it.copy(otaUrl = url) }
    }

    fun importFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在导入并验证特征文件…") }
            try {
                val outcome = store.importFromUri(uri)
                engine.clearTracks()
                manuallyPinnedEntityId = null
                _ui.update {
                    it.copy(
                        activePack = outcome.packMeta,
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        busyMessage = null
                    )
                }
                showBanner(outcome.message, isError = false)
            } catch (e: Throwable) {
                _ui.update { it.copy(busyMessage = null) }
                showBanner(e.message ?: "导入失败", isError = true)
            }
        }
    }

    fun activatePack(packId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在切换特征库…") }
            try {
                val meta = store.activatePack(packId)
                engine.clearTracks()
                manuallyPinnedEntityId = null
                _ui.update {
                    it.copy(
                        activePack = meta,
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        busyMessage = null
                    )
                }
                showBanner("已切换至「${meta.packName}」v${meta.revision}", isError = false)
            } catch (e: Throwable) {
                _ui.update { it.copy(busyMessage = null) }
                showBanner(e.message ?: "切换失败", isError = true)
            }
        }
    }

    fun deletePack(packId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val nextActive = store.deletePack(packId)
            engine.clearTracks()
            manuallyPinnedEntityId = null
            _ui.update {
                it.copy(
                    activePack = nextActive,
                    installedPacks = store.listInstalledPacks(),
                    allEntities = store.allEntities(),
                    selectedMatch = null,
                    sheetExpanded = false
                )
            }
            showBanner("已移除该特征库", isError = false)
        }
    }

    fun syncOta(urlOverride: String? = null) {
        val targetUrl = (urlOverride ?: _ui.value.otaUrl).trim()
        if (targetUrl.isBlank()) {
            showBanner("请先填写静态更新清单 URL (manifest.json)", isError = true)
            return
        }
        store.otaManifestUrl = targetUrl
        _ui.update { it.copy(otaUrl = targetUrl) }

        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在连接更新源…") }
            try {
                val res = otaClient.syncFromManifestUrl(targetUrl) { progress ->
                    _ui.update { it.copy(busyMessage = progress) }
                }
                if (res.updated) {
                    engine.clearTracks()
                    manuallyPinnedEntityId = null
                }
                _ui.update {
                    it.copy(
                        activePack = res.packMeta ?: store.activeMeta(),
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        busyMessage = null
                    )
                }
                showBanner(res.message, isError = false)
            } catch (e: Throwable) {
                _ui.update { it.copy(busyMessage = null) }
                showBanner("同步失败：${e.message ?: "网络错误"}", isError = true)
            }
        }
    }

    fun clearBanner() {
        _ui.update { it.copy(bannerMessage = null) }
    }

    private fun showBanner(message: String, isError: Boolean) {
        _ui.update { it.copy(bannerMessage = message, bannerIsError = isError) }
        viewModelScope.launch {
            delay(4_200L)
            _ui.update {
                if (it.bannerMessage == message) it.copy(bannerMessage = null) else it
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        engine.release()
    }
}

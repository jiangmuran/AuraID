package com.auraid.app.viewmodel

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.auraid.app.AuraIDApp
import com.auraid.app.data.ActionResponse
import com.auraid.app.data.ActionSpec
import com.auraid.app.data.FaceEntity
import com.auraid.app.data.MatchResult
import com.auraid.app.data.PackMeta
import com.auraid.app.engine.FrameAnalysisResult
import com.auraid.app.engine.TrackedFace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val workerBaseUrl: String = "",
    val workerApiKey: String = "",
    val autoActionEnabled: Boolean = true,
    val autoSyncIntervalHours: Int = 6,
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
    // Live Action Mode state
    val activeActionId: String? = null,
    val actionLoading: Boolean = false,
    val actionResponse: ActionResponse? = null,
    val actionError: String? = null,
    val busyMessage: String? = null,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false
)

class AuraViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AuraIDApp
    private val store = app.store
    private val otaClient = app.otaClient
    private val actionClient = app.actionClient
    private val engine = app.engine

    private val _ui = MutableStateFlow(AuraUiState())
    val ui: StateFlow<AuraUiState> = _ui.asStateFlow()

    @Volatile
    private var lastMatchedAt: Long = 0L

    @Volatile
    private var manuallyPinnedEntityId: String? = null

    @Volatile
    private var lastAutoActionEntityId: String? = null

    private var actionJob: Job? = null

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
                    workerBaseUrl = store.workerBaseUrl,
                    workerApiKey = store.workerApiKey,
                    autoActionEnabled = store.autoActionEnabled,
                    autoSyncIntervalHours = store.autoSyncIntervalHours,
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

            // Scheduled background auto-sync check (handles new phone / overdue periodic refresh silently)
            maybeRunScheduledAutoSync()
        }
    }

    private fun maybeRunScheduledAutoSync() {
        val intervalH = store.autoSyncIntervalHours
        if (intervalH <= 0) return
        val manifestUrl = resolveEffectiveSyncUrl() ?: return
        val lastMs = store.lastSyncTimestampMs
        val elapsedMs = System.currentTimeMillis() - lastMs
        val due = store.activeMeta() == null || elapsedMs >= intervalH * 3_600_000L
        if (!due) return

        runCatching {
            val res = otaClient.syncFromManifestUrl(manifestUrl, store.workerApiKey) {}
            if (res.updated) {
                engine.clearTracks()
                actionClient.clearCache()
                _ui.update {
                    it.copy(
                        activePack = res.packMeta ?: store.activeMeta(),
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities()
                    )
                }
                showBanner(res.message, isError = false)
            }
        }
    }

    private fun resolveEffectiveSyncUrl(): String? {
        val worker = store.workerBaseUrl.trim().trimEnd('/')
        if (worker.startsWith("http://") || worker.startsWith("https://")) {
            return "$worker/v1/sync/manifest.json"
        }
        val ota = store.otaManifestUrl.trim()
        if (ota.startsWith("http://") || ota.startsWith("https://")) {
            return ota
        }
        return null
    }

    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val front = _ui.value.isFrontCamera
        val result: FrameAnalysisResult = engine.analyzeFrame(imageProxy, front) ?: return
        val now = SystemClock.elapsedRealtime()
        val matchedFaces = result.faces.filter { it.match != null }

        var newlySelectedEntity: FaceEntity? = null

        _ui.update { state ->
            val prevEntityId = state.selectedMatch?.entity?.entityId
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
                if (now - lastMatchedAt > 2_400L) {
                    nextSelected = null
                }
            }

            val nextId = nextSelected?.entity?.entityId
            val entityChanged = nextId != prevEntityId
            if (entityChanged && nextSelected != null) {
                newlySelectedEntity = nextSelected.entity
            }

            state.copy(
                trackedFaces = result.faces,
                frameWidth = result.frameWidth,
                frameHeight = result.frameHeight,
                rotationDegrees = result.rotationDegrees,
                fps = result.fps,
                trackLatencyMs = result.trackLatencyMs,
                extractLatencyMs = result.extractLatencyMs ?: state.extractLatencyMs,
                selectedMatch = nextSelected,
                activeActionId = if (entityChanged) null else state.activeActionId,
                actionResponse = if (entityChanged) null else state.actionResponse,
                actionError = if (entityChanged) null else state.actionError,
                actionLoading = if (entityChanged) false else state.actionLoading
            )
        }

        val fresh = newlySelectedEntity
        if (fresh != null) {
            maybeAutoTriggerAction(fresh)
        }
    }

    private fun maybeAutoTriggerAction(entity: FaceEntity) {
        val state = _ui.value
        if (!state.autoActionEnabled) return
        if (state.workerBaseUrl.isBlank()) return
        if (lastAutoActionEntityId == entity.entityId) return
        val schema = state.activePack?.schemaDef ?: return
        val autoAction = schema.resolveFor(entity).actions.firstOrNull { it.autoFetch } ?: return
        lastAutoActionEntityId = entity.entityId
        runAction(entity, autoAction, forceRefresh = false)
    }

    fun runAction(entity: FaceEntity, action: ActionSpec, forceRefresh: Boolean = false) {
        actionJob?.cancel()
        actionJob = viewModelScope.launch(Dispatchers.IO) {
            _ui.update {
                it.copy(
                    activeActionId = action.id,
                    actionLoading = true,
                    actionError = null
                )
            }
            try {
                val resp = actionClient.execute(entity, action, forceRefresh = forceRefresh)
                _ui.update {
                    it.copy(
                        activeActionId = action.id,
                        actionLoading = false,
                        actionResponse = resp,
                        actionError = null
                    )
                }
            } catch (e: Throwable) {
                _ui.update {
                    it.copy(
                        activeActionId = action.id,
                        actionLoading = false,
                        actionResponse = null,
                        actionError = e.message ?: "在线查询失败"
                    )
                }
            }
        }
    }

    fun clearActionPanel() {
        actionJob?.cancel()
        _ui.update {
            it.copy(activeActionId = null, actionLoading = false, actionResponse = null, actionError = null)
        }
    }

    fun toggleCamera() {
        engine.clearTracks()
        manuallyPinnedEntityId = null
        lastAutoActionEntityId = null
        actionJob?.cancel()
        _ui.update {
            it.copy(
                isFrontCamera = !it.isFrontCamera,
                torchEnabled = false,
                trackedFaces = emptyList(),
                selectedMatch = null,
                sheetExpanded = false,
                activeActionId = null,
                actionResponse = null,
                actionError = null,
                actionLoading = false
            )
        }
    }

    fun toggleTorch() {
        _ui.update { if (it.isFrontCamera) it else it.copy(torchEnabled = !it.torchEnabled) }
    }

    fun selectFaceMatch(match: MatchResult) {
        val changed = _ui.value.selectedMatch?.entity?.entityId != match.entity.entityId
        manuallyPinnedEntityId = match.entity.entityId
        lastMatchedAt = SystemClock.elapsedRealtime()
        if (changed) {
            actionJob?.cancel()
            lastAutoActionEntityId = null
        }
        _ui.update {
            it.copy(
                selectedMatch = match,
                activeActionId = if (changed) null else it.activeActionId,
                actionResponse = if (changed) null else it.actionResponse,
                actionError = if (changed) null else it.actionError,
                actionLoading = if (changed) false else it.actionLoading
            )
        }
        if (changed) {
            maybeAutoTriggerAction(match.entity)
        }
    }

    fun setSheetExpanded(expanded: Boolean) {
        _ui.update { it.copy(sheetExpanded = expanded) }
    }

    fun dismissSelectedMatch() {
        manuallyPinnedEntityId = null
        lastAutoActionEntityId = null
        actionJob?.cancel()
        _ui.update {
            it.copy(
                selectedMatch = null,
                sheetExpanded = false,
                activeActionId = null,
                actionResponse = null,
                actionError = null,
                actionLoading = false
            )
        }
    }

    fun navigateTo(screen: ActiveScreen) {
        _ui.update {
            it.copy(
                activeScreen = screen,
                directoryDetailEntity = null,
                activeActionId = null,
                actionResponse = null,
                actionError = null,
                actionLoading = false
            )
        }
    }

    fun openDirectoryEntity(entity: FaceEntity?) {
        actionJob?.cancel()
        lastAutoActionEntityId = null
        _ui.update {
            it.copy(
                directoryDetailEntity = entity,
                activeActionId = null,
                actionResponse = null,
                actionError = null,
                actionLoading = false
            )
        }
    }

    fun updateThreshold(value: Float) {
        store.similarityThreshold = value
        _ui.update { it.copy(threshold = store.similarityThreshold) }
    }

    fun updateShowDiagnostics(show: Boolean) {
        store.showDiagnostics = show
        _ui.update { it.copy(showDiagnostics = show) }
    }

    fun saveWorkerConfig(baseUrl: String, apiKey: String) {
        store.workerBaseUrl = baseUrl
        store.workerApiKey = apiKey
        actionClient.clearCache()
        _ui.update {
            it.copy(
                workerBaseUrl = store.workerBaseUrl,
                workerApiKey = store.workerApiKey
            )
        }
    }

    fun updateAutoAction(enabled: Boolean) {
        store.autoActionEnabled = enabled
        _ui.update { it.copy(autoActionEnabled = enabled) }
    }

    fun updateAutoSyncInterval(hours: Int) {
        store.autoSyncIntervalHours = hours
        _ui.update { it.copy(autoSyncIntervalHours = hours) }
    }

    fun importFile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在导入并验证特征文件…") }
            try {
                val outcome = store.importFromUri(uri)
                engine.clearTracks()
                actionClient.clearCache()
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
                actionClient.clearCache()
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
            actionClient.clearCache()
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

    fun syncFromWorker(baseUrl: String, apiKey: String) {
        saveWorkerConfig(baseUrl, apiKey)
        val cleanBase = store.workerBaseUrl
        if (cleanBase.isBlank()) {
            showBanner("请先填写 Cloudflare Worker 网关地址", isError = true)
            return
        }
        syncOta("$cleanBase/v1/sync/manifest.json")
    }

    fun syncOta(urlOverride: String? = null) {
        val targetUrl = (urlOverride ?: _ui.value.otaUrl).trim()
        if (targetUrl.isBlank()) {
            showBanner("请先填写同步清单 URL (manifest.json)", isError = true)
            return
        }
        if (!targetUrl.endsWith("/v1/sync/manifest.json")) {
            store.otaManifestUrl = targetUrl
            _ui.update { it.copy(otaUrl = targetUrl) }
        }

        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在连接云端同步…") }
            try {
                val res = otaClient.syncFromManifestUrl(targetUrl, store.workerApiKey) { progress ->
                    _ui.update { it.copy(busyMessage = progress) }
                }
                if (res.updated) {
                    engine.clearTracks()
                    actionClient.clearCache()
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

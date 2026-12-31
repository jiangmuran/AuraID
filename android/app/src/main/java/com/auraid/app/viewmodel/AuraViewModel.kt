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
import com.auraid.app.data.WorkerAuth
import com.auraid.app.engine.FrameAnalysisResult
import com.auraid.app.engine.TrackedFace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    val faceHoldSeconds: Int = 5,
    val trackedFaces: List<TrackedFace> = emptyList(),
    val recentMatches: List<MatchResult> = emptyList(),
    val liveEntityIds: Set<String> = emptySet(),
    val frameWidth: Int = 1080,
    val frameHeight: Int = 1440,
    val rotationDegrees: Int = 90,
    val fps: Float = 0f,
    val trackLatencyMs: Float = 0f,
    val extractLatencyMs: Float? = null,
    val selectedMatch: MatchResult? = null,
    val sheetExpanded: Boolean = false,
    val directoryDetailEntity: FaceEntity? = null,
    val pendingExternalImportUri: Uri? = null,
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

    private data class LingeringFaceEntry(
        val face: TrackedFace,
        val lastSeenAt: Long
    )

    private data class RecentMatchEntry(
        val match: MatchResult,
        val lastSeenAt: Long
    )

    @Volatile
    private var lastMatchedAt: Long = 0L

    @Volatile
    private var manuallyPinnedEntityId: String? = null

    @Volatile
    private var suppressedEntityId: String? = null

    @Volatile
    private var lastAutoActionEntityId: String? = null

    private val sessionEpoch = AtomicLong(0L)
    private val actionRequestSeq = AtomicLong(0L)
    private val actionJobRef = AtomicReference<Job?>(null)

    private val lingerLock = Any()
    private val lingeringFaces = LinkedHashMap<String, LingeringFaceEntry>()
    private val recentMatchMemory = LinkedHashMap<String, RecentMatchEntry>()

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
                    showDiagnostics = store.showDiagnostics,
                    faceHoldSeconds = store.faceHoldSeconds
                )
            }
            val ok = engine.initialize()
            _ui.update {
                it.copy(
                    engineReady = ok,
                    engineError = if (ok) null else engine.initError
                )
            }

            maybeRunScheduledAutoSync()
        }
    }

    private fun cancelActionJob() {
        actionRequestSeq.incrementAndGet()
        actionJobRef.getAndSet(null)?.cancel()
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
            val effectiveKey = if (WorkerAuth.isSameOrigin(manifestUrl, store.workerBaseUrl)) store.workerApiKey else ""
            val res = otaClient.syncFromManifestUrl(manifestUrl, effectiveKey) {}
            if (res.updated) {
                sessionEpoch.incrementAndGet()
                engine.clearTracks()
                clearLingerMemory()
                actionClient.clearCache()
                cancelActionJob()
                manuallyPinnedEntityId = null
                suppressedEntityId = null
                lastAutoActionEntityId = null
                _ui.update {
                    it.copy(
                        activePack = res.packMeta ?: store.activeMeta(),
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        trackedFaces = emptyList(),
                        recentMatches = emptyList(),
                        liveEntityIds = emptySet(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        directoryDetailEntity = null,
                        activeActionId = null,
                        actionResponse = null,
                        actionError = null,
                        actionLoading = false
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

    private fun clearLingerMemory() {
        synchronized(lingerLock) {
            lingeringFaces.clear()
            recentMatchMemory.clear()
        }
    }

    private fun reticleHoldDurationMs(holdSec: Int): Long = when {
        holdSec < 0 -> 6_000L
        holdSec == 0 -> 0L
        else -> holdSec * 1_000L
    }

    private fun sheetHoldDurationMs(holdSec: Int): Long = when {
        holdSec < 0 -> Long.MAX_VALUE
        holdSec == 0 -> 1_800L
        holdSec <= 3 -> 4_500L
        holdSec <= 5 -> 8_000L
        else -> (holdSec + 5) * 1_000L
    }

    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val startEpoch = sessionEpoch.get()
        val front = _ui.value.isFrontCamera
        val result: FrameAnalysisResult = engine.analyzeFrame(imageProxy, front) ?: return
        // Discard stale frames processed across a camera toggle, dismiss, or pack swap
        if (sessionEpoch.get() != startEpoch) return

        val now = SystemClock.elapsedRealtime()
        val holdSec = _ui.value.faceHoldSeconds
        val reticleHoldMs = reticleHoldDurationMs(holdSec)
        val sheetHoldMs = sheetHoldDurationMs(holdSec)

        val liveMatchedFaces = result.faces.filter { it.match != null }
        val liveMatchedEntityIds = liveMatchedFaces.mapNotNullTo(HashSet()) { it.match?.entity?.entityId }
        val liveTrackIds = result.faces.mapTo(HashSet()) { it.trackId }

        val supId = suppressedEntityId
        if (supId != null && supId !in liveMatchedEntityIds) {
            suppressedEntityId = null
        }

        val mergedFaces: List<TrackedFace>
        val recentMatchesList: List<MatchResult>
        synchronized(lingerLock) {
            if (sessionEpoch.get() != startEpoch) return
            for (face in result.faces) {
                val m = face.match
                if (m != null) {
                    val eid = m.entity.entityId
                    // Remove any stale lingering entry for a different entity that previously owned this trackId
                    val staleIter = lingeringFaces.entries.iterator()
                    while (staleIter.hasNext()) {
                        val e = staleIter.next()
                        if (e.key != eid && e.value.face.trackId == face.trackId) {
                            staleIter.remove()
                        }
                    }
                    lingeringFaces[eid] = LingeringFaceEntry(face = face, lastSeenAt = now)
                    val prevRecent = recentMatchMemory[eid]
                    val bestMatch = if (prevRecent != null && prevRecent.match.cosine > m.cosine && now - prevRecent.lastSeenAt < 3_000L) {
                        prevRecent.match
                    } else {
                        m
                    }
                    recentMatchMemory[eid] = RecentMatchEntry(match = bestMatch, lastSeenAt = now)
                }
            }

            val out = ArrayList<TrackedFace>(result.faces.size + lingeringFaces.size)
            out.addAll(result.faces)

            val faceIter = lingeringFaces.entries.iterator()
            while (faceIter.hasNext()) {
                val entry = faceIter.next()
                val eid = entry.key
                val item = entry.value
                val age = now - item.lastSeenAt

                if (eid in liveMatchedEntityIds || item.face.trackId in liveTrackIds) {
                    continue
                }
                if (reticleHoldMs <= 0L || age > reticleHoldMs) {
                    faceIter.remove()
                    continue
                }

                val progress = (age.toFloat() / reticleHoldMs.toFloat()).coerceIn(0f, 1f)
                val alpha = if (progress <= 0.68f) {
                    0.85f
                } else {
                    val fadeT = ((progress - 0.68f) / 0.32f).coerceIn(0f, 1f)
                    0.85f * (1f - fadeT) + 0.22f * fadeT
                }
                out.add(
                    item.face.copy(
                        isAnalyzing = false,
                        isLingering = true,
                        lingerAlpha = alpha
                    )
                )
            }

            val recentIter = recentMatchMemory.entries.iterator()
            while (recentIter.hasNext()) {
                val item = recentIter.next().value
                val age = now - item.lastSeenAt
                if (sheetHoldMs != Long.MAX_VALUE && age > sheetHoldMs) {
                    recentIter.remove()
                }
            }

            if (recentMatchMemory.size > 10) {
                val oldestKeys = recentMatchMemory.entries
                    .sortedBy { it.value.lastSeenAt }
                    .take(recentMatchMemory.size - 10)
                    .map { it.key }
                oldestKeys.forEach { recentMatchMemory.remove(it) }
            }

            recentMatchesList = recentMatchMemory.values
                .sortedWith(
                    compareByDescending<RecentMatchEntry> { it.match.entity.entityId in liveMatchedEntityIds }
                        .thenByDescending { it.lastSeenAt }
                )
                .map { it.match }

            mergedFaces = out
        }

        if (sessionEpoch.get() != startEpoch) return

        var newlySelectedEntity: FaceEntity? = null
        var shouldCancelAction = false
        var expiredToNull = false

        _ui.update { state ->
            // Reset outer flags on every CAS retry
            newlySelectedEntity = null
            shouldCancelAction = false
            expiredToNull = false

            if (sessionEpoch.get() != startEpoch) return@update state

            val prevEntityId = state.selectedMatch?.entity?.entityId
            var nextSelected = state.selectedMatch
            val pinnedId = manuallyPinnedEntityId
            val activeSuppressed = suppressedEntityId

            if (liveMatchedFaces.isNotEmpty()) {
                lastMatchedAt = now
                val nonSuppressedLive = liveMatchedFaces.filter { it.match?.entity?.entityId != activeSuppressed }
                val pinnedMatch = pinnedId?.let { pid ->
                    liveMatchedFaces.firstOrNull { it.match?.entity?.entityId == pid }?.match
                        ?: recentMatchesList.firstOrNull { it.entity.entityId == pid }
                }
                val currentStillVisible = nextSelected?.let { sel ->
                    liveMatchedFaces.firstOrNull { it.match?.entity?.entityId == sel.entity.entityId }?.match
                }
                val currentStillRecent = nextSelected?.let { sel ->
                    recentMatchesList.firstOrNull { it.entity.entityId == sel.entity.entityId }
                }
                nextSelected = pinnedMatch
                    ?: currentStillVisible
                    ?: (if (state.sheetExpanded) currentStillRecent else null)
                    ?: nonSuppressedLive.maxByOrNull { it.rect.width * it.rect.height }?.match
            } else if (!state.sheetExpanded && nextSelected != null) {
                if (sheetHoldMs != Long.MAX_VALUE && now - lastMatchedAt > sheetHoldMs) {
                    nextSelected = null
                    expiredToNull = true
                }
            }

            val nextId = nextSelected?.entity?.entityId
            val entityChanged = nextId != prevEntityId
            if (entityChanged) {
                shouldCancelAction = true
                if (nextSelected != null) {
                    newlySelectedEntity = nextSelected.entity
                }
            }

            state.copy(
                trackedFaces = mergedFaces,
                recentMatches = recentMatchesList,
                liveEntityIds = liveMatchedEntityIds,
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

        if (expiredToNull) {
            manuallyPinnedEntityId = null
            lastAutoActionEntityId = null
        }
        if (shouldCancelAction) {
            cancelActionJob()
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
        val seq = actionRequestSeq.incrementAndGet()
        val targetEntityId = entity.entityId
        val newJob = viewModelScope.launch(Dispatchers.IO) {
            _ui.update {
                if (actionRequestSeq.get() != seq) return@update it
                it.copy(
                    activeActionId = action.id,
                    actionLoading = true,
                    actionError = null
                )
            }
            try {
                val resp = actionClient.execute(entity, action, forceRefresh = forceRefresh)
                if (!isActive || actionRequestSeq.get() != seq) return@launch
                _ui.update { state ->
                    val currentEntityId = when (state.activeScreen) {
                        ActiveScreen.DIRECTORY -> state.directoryDetailEntity?.entityId
                        ActiveScreen.CAMERA -> state.selectedMatch?.entity?.entityId
                        ActiveScreen.LIBRARY -> null
                    }
                    if (actionRequestSeq.get() != seq || currentEntityId != targetEntityId) {
                        return@update state
                    }
                    state.copy(
                        activeActionId = action.id,
                        actionLoading = false,
                        actionResponse = resp,
                        actionError = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!isActive || actionRequestSeq.get() != seq) return@launch
                _ui.update { state ->
                    if (actionRequestSeq.get() != seq) return@update state
                    state.copy(
                        activeActionId = action.id,
                        actionLoading = false,
                        actionResponse = null,
                        actionError = e.message ?: "在线查询失败"
                    )
                }
            }
        }
        actionJobRef.getAndSet(newJob)?.cancel()
    }

    fun clearActionPanel() {
        cancelActionJob()
        _ui.update {
            it.copy(activeActionId = null, actionLoading = false, actionResponse = null, actionError = null)
        }
    }

    fun toggleCamera() {
        sessionEpoch.incrementAndGet()
        engine.clearTracks()
        clearLingerMemory()
        manuallyPinnedEntityId = null
        suppressedEntityId = null
        lastAutoActionEntityId = null
        cancelActionJob()
        _ui.update {
            it.copy(
                isFrontCamera = !it.isFrontCamera,
                torchEnabled = false,
                trackedFaces = emptyList(),
                recentMatches = emptyList(),
                liveEntityIds = emptySet(),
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
        suppressedEntityId = null
        lastMatchedAt = SystemClock.elapsedRealtime()
        if (changed) {
            cancelActionJob()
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
        sessionEpoch.incrementAndGet()
        val dismissedId = _ui.value.selectedMatch?.entity?.entityId
        suppressedEntityId = if (dismissedId != null && dismissedId in _ui.value.liveEntityIds) dismissedId else null
        manuallyPinnedEntityId = null
        lastAutoActionEntityId = null
        cancelActionJob()
        clearLingerMemory()
        _ui.update {
            it.copy(
                trackedFaces = it.trackedFaces.filterNot { f -> f.isLingering },
                recentMatches = emptyList(),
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
        cancelActionJob()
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
        cancelActionJob()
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

    fun requestExternalImport(uri: Uri) {
        _ui.update { it.copy(pendingExternalImportUri = uri) }
    }

    fun cancelExternalImport() {
        _ui.update { it.copy(pendingExternalImportUri = null) }
    }

    fun confirmExternalImport() {
        val uri = _ui.value.pendingExternalImportUri ?: return
        _ui.update { it.copy(pendingExternalImportUri = null) }
        importFile(uri)
    }

    fun updateThreshold(value: Float) {
        store.similarityThreshold = value
        _ui.update { it.copy(threshold = store.similarityThreshold) }
    }

    fun updateShowDiagnostics(show: Boolean) {
        store.showDiagnostics = show
        _ui.update { it.copy(showDiagnostics = show) }
    }

    fun updateFaceHoldSeconds(seconds: Int) {
        store.faceHoldSeconds = seconds
        if (seconds == 0) {
            clearLingerMemory()
            manuallyPinnedEntityId = null
        }
        _ui.update { it.copy(faceHoldSeconds = seconds) }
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
                sessionEpoch.incrementAndGet()
                engine.clearTracks()
                clearLingerMemory()
                actionClient.clearCache()
                cancelActionJob()
                manuallyPinnedEntityId = null
                suppressedEntityId = null
                lastAutoActionEntityId = null
                _ui.update {
                    it.copy(
                        activePack = outcome.packMeta,
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        trackedFaces = emptyList(),
                        recentMatches = emptyList(),
                        liveEntityIds = emptySet(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        directoryDetailEntity = null,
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
                sessionEpoch.incrementAndGet()
                engine.clearTracks()
                clearLingerMemory()
                actionClient.clearCache()
                cancelActionJob()
                manuallyPinnedEntityId = null
                suppressedEntityId = null
                lastAutoActionEntityId = null
                _ui.update {
                    it.copy(
                        activePack = meta,
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        trackedFaces = emptyList(),
                        recentMatches = emptyList(),
                        liveEntityIds = emptySet(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        directoryDetailEntity = null,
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
            _ui.update { it.copy(busyMessage = "正在移除特征库…") }
            try {
                val nextActive = store.deletePack(packId)
                sessionEpoch.incrementAndGet()
                engine.clearTracks()
                clearLingerMemory()
                actionClient.clearCache()
                cancelActionJob()
                manuallyPinnedEntityId = null
                suppressedEntityId = null
                lastAutoActionEntityId = null
                _ui.update {
                    it.copy(
                        activePack = nextActive,
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        trackedFaces = emptyList(),
                        recentMatches = emptyList(),
                        liveEntityIds = emptySet(),
                        selectedMatch = null,
                        sheetExpanded = false,
                        directoryDetailEntity = null,
                        busyMessage = null
                    )
                }
                showBanner("已移除该特征库", isError = false)
            } catch (e: Throwable) {
                _ui.update { it.copy(busyMessage = null) }
                showBanner(e.message ?: "移除失败", isError = true)
            }
        }
    }

    fun syncFromWorker(baseUrl: String, apiKey: String) {
        saveWorkerConfig(baseUrl, apiKey)
        val cleanBase = store.workerBaseUrl
        if (cleanBase.isBlank()) {
            showBanner("请先填写远程网关地址", isError = true)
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

        val effectiveKey = if (WorkerAuth.isSameOrigin(targetUrl, store.workerBaseUrl)) store.workerApiKey else ""

        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(busyMessage = "正在连接云端同步…") }
            try {
                val res = otaClient.syncFromManifestUrl(targetUrl, effectiveKey) { progress ->
                    _ui.update { it.copy(busyMessage = progress) }
                }
                if (res.updated) {
                    sessionEpoch.incrementAndGet()
                    engine.clearTracks()
                    clearLingerMemory()
                    actionClient.clearCache()
                    cancelActionJob()
                    manuallyPinnedEntityId = null
                    suppressedEntityId = null
                    lastAutoActionEntityId = null
                }
                _ui.update {
                    it.copy(
                        activePack = res.packMeta ?: store.activeMeta(),
                        installedPacks = store.listInstalledPacks(),
                        allEntities = store.allEntities(),
                        trackedFaces = if (res.updated) emptyList() else it.trackedFaces,
                        recentMatches = if (res.updated) emptyList() else it.recentMatches,
                        liveEntityIds = if (res.updated) emptySet() else it.liveEntityIds,
                        selectedMatch = if (res.updated) null else it.selectedMatch,
                        sheetExpanded = if (res.updated) false else it.sheetExpanded,
                        directoryDetailEntity = if (res.updated) null else it.directoryDetailEntity,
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
        cancelActionJob()
        engine.release()
    }
}

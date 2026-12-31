package com.auraid.app.ui.camera

import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * High-resolution 4:3 CameraX preview + 1440x1080 KEEP_ONLY_LATEST analyzer
 * with proper unbindAll() lifecycle cleanup, native pinch-to-zoom, and tap-to-focus.
 */
@Composable
fun CameraPreviewView(
    isFrontCamera: Boolean,
    torchEnabled: Boolean,
    enabled: Boolean,
    onFrame: (ImageProxy) -> Unit,
    onZoomChanged: (Float) -> Unit = {},
    onHasFlashChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }

    val latestOnFrame by rememberUpdatedState(onFrame)
    val latestOnZoomChanged by rememberUpdatedState(onZoomChanged)
    val latestOnHasFlashChanged by rememberUpdatedState(onHasFlashChanged)

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
        }
    }

    // Pinch-to-zoom & tap-to-focus gestures (with gesture state guard to avoid refocus after pinch release)
    LaunchedEffect(boundCamera) {
        val cam = boundCamera
        if (cam == null) {
            previewView.setOnTouchListener(null)
            latestOnHasFlashChanged(false)
            return@LaunchedEffect
        }
        latestOnZoomChanged(cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f)
        latestOnHasFlashChanged(cam.cameraInfo.hasFlashUnit())

        var scaledInGesture = false
        val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    scaledInGesture = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val zs = cam.cameraInfo.zoomState.value ?: return false
                    val minZ = zs.minZoomRatio
                    val maxZ = zs.maxZoomRatio.coerceAtMost(6f).coerceAtLeast(minZ)
                    val next = (zs.zoomRatio * detector.scaleFactor).coerceIn(minZ, maxZ)
                    cam.cameraControl.setZoomRatio(next)
                    latestOnZoomChanged(next)
                    return true
                }
            }
        )

        previewView.setOnTouchListener { v, event ->
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                scaledInGesture = false
            }
            scaleDetector.onTouchEvent(event)
            if (action == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount > 1) {
                scaledInGesture = true
            }
            if (!scaledInGesture && !scaleDetector.isInProgress && action == MotionEvent.ACTION_UP && event.pointerCount == 1) {
                val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                val focusAction = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS)
                    .build()
                cam.cameraControl.startFocusAndMetering(focusAction)
                v.performClick()
            }
            true
        }
    }

    LaunchedEffect(boundCamera, torchEnabled, isFrontCamera) {
        val cam = boundCamera ?: return@LaunchedEffect
        if (cam.cameraInfo.hasFlashUnit()) {
            cam.cameraControl.enableTorch(torchEnabled && !isFrontCamera)
        }
    }

    // Bind & cleanly unbind CameraX whenever screen visibility, lifecycle, or lens changes
    DisposableEffect(lifecycleOwner, isFrontCamera, enabled) {
        var active = true
        var activeProvider: ProcessCameraProvider? = null
        var activeAnalysis: ImageAnalysis? = null

        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val cameraProvider = runCatching { providerFuture.get() }.getOrNull() ?: return@addListener
            activeProvider = cameraProvider
            if (!active || !enabled || analyzerExecutor.isShutdown) {
                runCatching { cameraProvider.unbindAll() }
                boundCamera = null
                return@addListener
            }

            cameraProvider.unbindAll()
            val selector = if (isFrontCamera) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            val previewResolution = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(previewResolution)
                .build()
                .also { it.surfaceProvider = previewView.surfaceProvider }

            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1440, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
            activeAnalysis = analysis

            analysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                try {
                    if (active) {
                        latestOnFrame(imageProxy)
                    }
                } finally {
                    imageProxy.close()
                }
            }

            runCatching {
                boundCamera = cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            active = false
            runCatching { activeAnalysis?.clearAnalyzer() }
            runCatching { activeProvider?.unbindAll() }
            boundCamera = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            analyzerExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

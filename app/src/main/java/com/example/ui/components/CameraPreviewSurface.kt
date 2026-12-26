package com.example.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix as ComposeColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import com.example.camera.FocusReticleState
import java.util.Locale
import com.example.camera.LivePortraitMaskFrame
import com.example.camera.OpticaPhotoEffect
import com.example.camera.PhotoEffects
import com.example.camera.PreviewSurfaceHandle
import com.example.camera.PreviewSurfaceInput
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraSize
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
import com.example.camera.model.SubjectBoxNorm
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

private val surfaceTokenGenerator = AtomicLong(0L)

private val pixelCopyHandler: Handler by lazy {
    val thread = HandlerThread("OpticaPixelCopy").apply { start() }
    Handler(thread.looper)
}

@Composable
fun CameraPreviewSurface(
    surfaceKey: String,
    useSurfaceView: Boolean,
    previewSize: CameraSize?,
    facing: CameraFacingKind,
    cameraMode: OpticaCameraMode,
    aspectRatio: OpticaAspectRatio,
    showGrid: Boolean,
    focusReticle: FocusReticleState?,
    captureFlashTick: Long,
    cameraId: String? = null,
    onSurfaceAvailable: (PreviewSurfaceHandle) -> Unit,
    onSurfaceDestroyed: (Long) -> Unit,
    onTapToFocus: (sensorNormX: Float, sensorNormY: Float, viewX: Float, viewY: Float, displayNormX: Float, displayNormY: Float) -> Unit,
    onFocusExposureBiasChange: (Float) -> Unit = {},
    onFocusExposureInteraction: () -> Unit = {},
    onPinchZoomScale: (Float) -> Unit = {},
    onRegisterSnapshotProvider: ((() -> Bitmap?) -> Unit) = {},
    yuvFallbackBitmap: Bitmap? = null,
    livePortraitMaskFlow: StateFlow<LivePortraitMaskFrame?>? = null,
    trackedSubjectBox: SubjectBoxNorm? = null,
    subjectTrackingEnabled: Boolean = true,
    detectedFaceBoxes: List<SubjectBoxNorm> = emptyList(),
    faceDetectionEnabled: Boolean = false,
    portraitApertureFStop: Float = 2.8f,
    liveFocusDistanceNorm: Float = 0.5f,
    liveAfFocused: Boolean = true,
    transitionBitmap: Bitmap? = null,
    transitionAnchorZoom: Float = 1.0f,
    currentGlobalZoom: Float = 1.0f,
    macroBridgeScale: Float = 1.0f,
    transitionAlignDxNorm: Float = 0f,
    transitionAlignDyNorm: Float = 0f,
    isZoomHandoverActive: Boolean = false,
    isAwaitingFirstFrame: Boolean = false,
    activePhotoEffect: OpticaPhotoEffect = OpticaPhotoEffect.ORIGINAL,
    onFirstFrameRendered: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val displayRotation = currentDisplayRotation(context)
    val latestOnAvailable by rememberUpdatedState(onSurfaceAvailable)
    val latestOnDestroyed by rememberUpdatedState(onSurfaceDestroyed)
    val latestPreviewSize by rememberUpdatedState(previewSize)
    val latestDisplayRotation by rememberUpdatedState(displayRotation)
    val latestPortraitAperture by rememberUpdatedState(portraitApertureFStop)
    val latestOnPinchZoom by rememberUpdatedState(onPinchZoomScale)
    val latestIsAwaitingFirstFrame by rememberUpdatedState(isAwaitingFirstFrame)
    val latestOnFirstFrameRendered by rememberUpdatedState(onFirstFrameRendered)

    var flashVisible by remember { mutableStateOf(false) }
    LaunchedEffect(captureFlashTick) {
        if (captureFlashTick > 0L) {
            flashVisible = true
            delay(85L)
            flashVisible = false
        }
    }

    val bufferAspect = remember(previewSize, displayRotation) {
        if (previewSize == null || previewSize.height == 0 || previewSize.width == 0) {
            3f / 4f
        } else {
            val isLandscapeDisplay = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
            if (isLandscapeDisplay) {
                previewSize.width.toFloat() / previewSize.height.toFloat()
            } else {
                previewSize.height.toFloat() / previewSize.width.toFloat()
            }
        }
    }

    var textureViewRef by remember(surfaceKey) { mutableStateOf<TextureView?>(null) }
    var surfaceViewRef by remember(surfaceKey) { mutableStateOf<SurfaceView?>(null) }
    var activePortraitGlRenderer by remember(surfaceKey) { mutableStateOf<PortraitPreviewGLRenderer?>(null) }

    DisposableEffect(surfaceKey, useSurfaceView, textureViewRef, surfaceViewRef, yuvFallbackBitmap) {
        val provider: () -> Bitmap? = {
            if (useSurfaceView) {
                yuvFallbackBitmap ?: captureSurfaceViewSnapshot(surfaceViewRef)
            } else {
                runCatching {
                    val tv = textureViewRef
                    if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                        val scale = minOf(1f, 720f / maxOf(tv.width, tv.height).toFloat())
                        val snapW = (tv.width * scale).roundToInt().coerceAtLeast(160)
                        val snapH = (tv.height * scale).roundToInt().coerceAtLeast(160)
                        tv.getBitmap(snapW, snapH)
                    } else {
                        null
                    }
                }.getOrNull()
            }
        }
        onRegisterSnapshotProvider(provider)
        onDispose {}
    }

    val activeEffectPaint = remember(activePhotoEffect) {
        val cm = PhotoEffects.colorMatrixFor(activePhotoEffect)
        if (cm != null) {
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(cm)
            }
        } else {
            null
        }
    }
    val activeComposeColorFilter = remember(activePhotoEffect) {
        PhotoEffects.colorMatrixFor(activePhotoEffect)?.let { cm ->
            ColorFilter.colorMatrix(ComposeColorMatrix(cm.array))
        }
    }

    LaunchedEffect(surfaceKey, useSurfaceView, textureViewRef, activeEffectPaint) {
        if (useSurfaceView) return@LaunchedEffect
        val tv = textureViewRef ?: return@LaunchedEffect
        if (activeEffectPaint != null) {
            tv.setLayerType(View.LAYER_TYPE_HARDWARE, activeEffectPaint)
        } else {
            tv.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    LaunchedEffect(surfaceKey, useSurfaceView, previewSize, displayRotation, textureViewRef, aspectRatio, cameraMode, isAwaitingFirstFrame) {
        if (useSurfaceView || cameraMode == OpticaCameraMode.BOKEH || isAwaitingFirstFrame) return@LaunchedEffect
        val tv = textureViewRef ?: return@LaunchedEffect
        if (tv.width > 0 && tv.height > 0 && previewSize != null) {
            configureTextureTransform(tv, tv.width, tv.height, previewSize, displayRotation)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val containerAspect = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else 0.5625f
        val isLandscapeDisplay = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270

        val rawDesiredFrameAspect: Float = when {
            aspectRatio == OpticaAspectRatio.FULL_SCREEN && cameraMode != OpticaCameraMode.VIDEO ->
                containerAspect
            cameraMode == OpticaCameraMode.VIDEO ->
                if (isLandscapeDisplay) 16f / 9f else 9f / 16f
            aspectRatio == OpticaAspectRatio.RATIO_16_9 ->
                if (isLandscapeDisplay) 16f / 9f else 9f / 16f
            else ->
                if (isLandscapeDisplay) 4f / 3f else 3f / 4f
        }
        val desiredFrameAspect = rawDesiredFrameAspect

        val frameModifier = if (abs(desiredFrameAspect - containerAspect) < 0.005f) {
            Modifier.fillMaxSize()
        } else if (containerAspect > desiredFrameAspect) {
            Modifier
                .fillMaxSize()
                .aspectRatio(desiredFrameAspect, matchHeightConstraintsFirst = true)
        } else {
            Modifier
                .fillMaxSize()
                .aspectRatio(desiredFrameAspect, matchHeightConstraintsFirst = false)
        }

        // Dimension-synced rack-focus handover with LOCKED aspect ratio and ZERO stretching:
        // outgoing frame keeps its exact aspect geometry, scales gently toward the incoming lens
        // FOV, pulls smoothly through a soft rack-focus blur (0 -> peak -> 0), then dissolves cleanly
        // into the sharp incoming optical stream.
        var activeTransitionBmp by remember { mutableStateOf<Bitmap?>(null) }
        var activeBlurredBmp by remember { mutableStateOf<Bitmap?>(null) }
        var activeSnapshotAspect by remember { mutableFloatStateOf(3f / 4f) }
        var activeAnchorZoom by remember { mutableFloatStateOf(1f) }
        val transitionAlphaAnim = remember { Animatable(0f) }
        val blurBlendAnim = remember { Animatable(0f) }
        val snapScaleAnim = remember { Animatable(1f) }

        val targetHandoverScale = remember(isZoomHandoverActive, currentGlobalZoom, activeAnchorZoom, transitionAnchorZoom) {
            val anchor = if (activeTransitionBmp != null) activeAnchorZoom else transitionAnchorZoom
            if (isZoomHandoverActive && anchor > 0.05f) {
                (currentGlobalZoom / anchor).coerceIn(0.46f, 2.25f)
            } else {
                1.0f
            }
        }

        LaunchedEffect(targetHandoverScale, transitionBitmap) {
            if (transitionBitmap != null) {
                snapScaleAnim.animateTo(
                    targetValue = targetHandoverScale,
                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                )
            }
        }

        LaunchedEffect(transitionBitmap, isZoomHandoverActive) {
            if (transitionBitmap != null) {
                val snapAspect = if (transitionBitmap.height > 0) {
                    (transitionBitmap.width.toFloat() / transitionBitmap.height.toFloat()).coerceIn(0.35f, 2.8f)
                } else {
                    desiredFrameAspect
                }
                if (activeTransitionBmp !== transitionBitmap) {
                    activeTransitionBmp = transitionBitmap
                    activeSnapshotAspect = snapAspect
                    activeAnchorZoom = transitionAnchorZoom.coerceAtLeast(0.1f)
                    activeBlurredBmp = createFastSoftBlur(transitionBitmap)
                    blurBlendAnim.snapTo(0f)
                    snapScaleAnim.snapTo(1f)
                }
                transitionAlphaAnim.snapTo(1f)
                // Smooth focus-pull out into soft optical defocus while the incoming lens initializes
                blurBlendAnim.animateTo(
                    targetValue = 0.96f,
                    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                )
            } else if (activeTransitionBmp != null) {
                // Rack focus gently back toward sharp while cross-dissolving into the live incoming feed
                transitionAlphaAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                )
                activeTransitionBmp = null
                activeBlurredBmp = null
                blurBlendAnim.snapTo(0f)
                snapScaleAnim.snapTo(1f)
            }
        }

        val hasTransitionOverlay = (transitionBitmap ?: activeTransitionBmp) != null &&
            (transitionBitmap != null || transitionAlphaAnim.value > 0.005f)
        val hideLiveWhileSwitching = hasTransitionOverlay && isAwaitingFirstFrame
        val liveSurfaceModifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = if (hideLiveWhileSwitching) 0f else 1f
            }

        Box(
            modifier = frameModifier
                .clipToBounds()
                .background(Color.Black)
                .graphicsLayer {
                    val baseScale = if (macroBridgeScale > 1.001f) macroBridgeScale else 1.0f
                    scaleX = baseScale
                    scaleY = baseScale
                }
                .pointerInput(facing, displayRotation) {
                    detectTapGestures { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val nx = (offset.x / w).coerceIn(0f, 1f)
                        val ny = (offset.y / h).coerceIn(0f, 1f)
                        activePortraitGlRenderer?.updateFocusPoint(nx, ny, afFocused = false)
                        val (sensorX, sensorY) = mapTapToSensorNormalized(nx, ny, facing, displayRotation)
                        onTapToFocus(sensorX, sensorY, offset.x, offset.y, nx, ny)
                    }
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount >= 2) {
                                val zoomChange = event.calculateZoom()
                                if (abs(zoomChange - 1f) > 0.002f) {
                                    latestOnPinchZoom(zoomChange)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(modifier = liveSurfaceModifier) {
                key(surfaceKey) {
                val viewToken = remember(surfaceKey) { surfaceTokenGenerator.incrementAndGet() }
                if (useSurfaceView) {
                    // Keep SurfaceView at native buffer aspect inside clipped frame to prevent stretching
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val frameBoxAspect = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else 0.75f
                        val svModifier = if (frameBoxAspect > bufferAspect) {
                            Modifier
                                .fillMaxSize()
                                .aspectRatio(bufferAspect, matchHeightConstraintsFirst = false)
                        } else {
                            Modifier
                                .fillMaxSize()
                                .aspectRatio(bufferAspect, matchHeightConstraintsFirst = true)
                        }
                        AndroidView(
                            modifier = svModifier,
                            factory = { ctx ->
                                SurfaceView(ctx).apply {
                                    surfaceViewRef = this
                                    latestPreviewSize?.let { size ->
                                        if (size.width > 0 && size.height > 0) {
                                            holder.setFixedSize(size.width, size.height)
                                        }
                                    }
                                    holder.addCallback(object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(holder: SurfaceHolder) {
                                            latestPreviewSize?.let { size ->
                                                if (size.width > 0 && size.height > 0) {
                                                    holder.setFixedSize(size.width, size.height)
                                                }
                                            }
                                        }

                                        override fun surfaceChanged(
                                            holder: SurfaceHolder,
                                            format: Int,
                                            width: Int,
                                            height: Int,
                                        ) {
                                            val s = holder.surface
                                            if (s != null && s.isValid) {
                                                latestOnAvailable(
                                                    PreviewSurfaceHandle(
                                                        token = viewToken,
                                                        key = surfaceKey,
                                                        input = PreviewSurfaceInput(
                                                            surface = s,
                                                            surfaceTexture = null,
                                                            isSurfaceView = true,
                                                            viewWidth = width,
                                                            viewHeight = height,
                                                            captureFullResPreview = {
                                                                captureFullResSurfaceViewSnapshot(surfaceViewRef)
                                                            },
                                                        ),
                                                    ),
                                                )
                                            }
                                        }

                                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                                            latestOnDestroyed(viewToken)
                                        }
                                    })
                                }
                            },
                            update = { sv ->
                                surfaceViewRef = sv
                                previewSize?.let { size ->
                                    if (size.width > 0 && size.height > 0) {
                                        sv.holder.setFixedSize(size.width, size.height)
                                    }
                                }
                            },
                        )
                    }
                } else if (cameraMode == OpticaCameraMode.BOKEH) {
                    val glRenderer = remember(surfaceKey) {
                        PortraitPreviewGLRenderer(
                            mainHandler = mainHandler,
                            onCameraSurfaceReady = { camSurfaceTexture, w, h ->
                                latestOnAvailable(
                                    PreviewSurfaceHandle(
                                        token = viewToken,
                                        key = surfaceKey,
                                        input = PreviewSurfaceInput(
                                            surface = null,
                                            surfaceTexture = camSurfaceTexture,
                                            isSurfaceView = false,
                                            viewWidth = w,
                                            viewHeight = h,
                                        ),
                                    ),
                                )
                            },
                            onFirstFrameRendered = {
                                latestOnFirstFrameRendered(surfaceKey)
                            },
                        )
                    }
                    DisposableEffect(glRenderer) {
                        activePortraitGlRenderer = glRenderer
                        onDispose {
                            if (activePortraitGlRenderer === glRenderer) {
                                activePortraitGlRenderer = null
                            }
                            glRenderer.release()
                        }
                    }
                    var lastPortraitLensSession by remember(glRenderer) {
                        mutableStateOf<Pair<String?, CameraFacingKind>?>(null)
                    }
                    LaunchedEffect(glRenderer, cameraId, facing) {
                        glRenderer.updateLensProfile(cameraId, facing)
                        val nextSession = cameraId to facing
                        if (lastPortraitLensSession != null && lastPortraitLensSession != nextSession) {
                            glRenderer.notifyNewCameraSession()
                        }
                        lastPortraitLensSession = nextSession
                    }
                    LaunchedEffect(glRenderer, previewSize, displayRotation, portraitApertureFStop) {
                        glRenderer.updateCameraConfig(previewSize, displayRotation, portraitApertureFStop)
                    }
                    LaunchedEffect(glRenderer, liveFocusDistanceNorm, liveAfFocused) {
                        glRenderer.updateFocusTelemetry(liveAfFocused, liveFocusDistanceNorm)
                    }
                    LaunchedEffect(glRenderer, livePortraitMaskFlow) {
                        livePortraitMaskFlow?.collect { maskFrame ->
                            glRenderer.updateLiveMask(maskFrame)
                        }
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                textureViewRef = this
                                addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                                    val w = right - left
                                    val h = bottom - top
                                    if (w > 0 && h > 0) {
                                        glRenderer.updateViewSize(w, h)
                                    }
                                }
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        glRenderer.start(
                                            windowSurface = surface,
                                            width = width,
                                            height = height,
                                            initialPreviewSize = latestPreviewSize,
                                            initialDisplayRotation = latestDisplayRotation,
                                            initialApertureFStop = latestPortraitAperture,
                                        )
                                    }

                                    override fun onSurfaceTextureSizeChanged(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        glRenderer.updateViewSize(width, height)
                                        glRenderer.updateCameraConfig(
                                            latestPreviewSize,
                                            latestDisplayRotation,
                                            latestPortraitAperture,
                                        )
                                    }

                                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                        glRenderer.release()
                                        latestOnDestroyed(viewToken)
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                                }
                            }
                        },
                        update = { tv ->
                            textureViewRef = tv
                        },
                    )
                } else {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                textureViewRef = this
                                addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                                    val w = right - left
                                    val h = bottom - top
                                    if (w > 0 && h > 0 && !latestIsAwaitingFirstFrame) {
                                        configureTextureTransform(
                                            v as TextureView,
                                            w,
                                            h,
                                            latestPreviewSize,
                                            latestDisplayRotation,
                                        )
                                    }
                                }
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        if (!latestIsAwaitingFirstFrame) {
                                            configureTextureTransform(
                                                this@apply,
                                                width,
                                                height,
                                                latestPreviewSize,
                                                latestDisplayRotation,
                                            )
                                        }
                                        latestOnAvailable(
                                            PreviewSurfaceHandle(
                                                token = viewToken,
                                                key = surfaceKey,
                                                input = PreviewSurfaceInput(
                                                    surface = null,
                                                    surfaceTexture = surface,
                                                    isSurfaceView = false,
                                                    viewWidth = width,
                                                    viewHeight = height,
                                                ),
                                            ),
                                        )
                                    }

                                    override fun onSurfaceTextureSizeChanged(
                                        surface: SurfaceTexture,
                                        width: Int,
                                        height: Int,
                                    ) {
                                        if (!latestIsAwaitingFirstFrame) {
                                            configureTextureTransform(
                                                this@apply,
                                                width,
                                                height,
                                                latestPreviewSize,
                                                latestDisplayRotation,
                                            )
                                        }
                                    }

                                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                        latestOnDestroyed(viewToken)
                                        return true
                                    }

                                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                                        if (latestIsAwaitingFirstFrame) {
                                            latestOnFirstFrameRendered(surfaceKey)
                                        }
                                    }
                                }
                            }
                        },
                        update = { tv ->
                            textureViewRef = tv
                            if (tv.width > 0 && tv.height > 0 && previewSize != null && !latestIsAwaitingFirstFrame) {
                                configureTextureTransform(tv, tv.width, tv.height, previewSize, displayRotation)
                            }
                        },
                    )
                }
            }

            }

            if (yuvFallbackBitmap != null) {
                LaunchedEffect(yuvFallbackBitmap, isAwaitingFirstFrame) {
                    if (isAwaitingFirstFrame) {
                        latestOnFirstFrameRendered(surfaceKey)
                    }
                }
                val imageBitmap = remember(yuvFallbackBitmap) { yuvFallbackBitmap.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    colorFilter = activeComposeColorFilter,
                    modifier = liveSurfaceModifier,
                )
            }

            if (showGrid) {
                ViewfinderGridOverlay(modifier = Modifier.fillMaxSize())
            }

            val activeTrackedBox = if (subjectTrackingEnabled) trackedSubjectBox else null
            val hasReticleOrTrack = focusReticle != null || activeTrackedBox != null
            if (cameraMode == OpticaCameraMode.BOKEH || hasReticleOrTrack) {
                val liveMask = if (cameraMode == OpticaCameraMode.BOKEH) {
                    livePortraitMaskFlow?.collectAsState()?.value
                } else {
                    null
                }
                FocusReticleOverlay(
                    reticle = focusReticle,
                    trackedSubjectBox = activeTrackedBox,
                    visible = hasReticleOrTrack,
                    accentColor = MaterialTheme.colorScheme.tertiary,
                    livePortraitMask = liveMask,
                    onExposureBiasChange = onFocusExposureBiasChange,
                    onExposureInteraction = onFocusExposureInteraction,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            var lastStableFaces by remember { mutableStateOf<List<SubjectBoxNorm>>(emptyList()) }
            if (detectedFaceBoxes.isNotEmpty()) {
                lastStableFaces = detectedFaceBoxes
            }
            AnimatedVisibility(
                visible = faceDetectionEnabled && detectedFaceBoxes.isNotEmpty(),
                enter = fadeIn(animationSpec = tween(140)),
                exit = fadeOut(animationSpec = tween(260)),
            ) {
                MultiFaceOverlay(
                    faces = if (detectedFaceBoxes.isNotEmpty()) detectedFaceBoxes else lastStableFaces,
                    accentColor = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            AnimatedVisibility(
                visible = flashVisible,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.55f)),
                )
            }
        }

        // Transition snapshot overlay rendered OUTSIDE frameModifier with its own locked
        // aspect ratio so switching aspect ratios, modes, or physical lenses NEVER stretches it.
        val bmpToRender = transitionBitmap ?: activeTransitionBmp
        val blurBmpToRender = activeBlurredBmp
        val currentAlpha = if (transitionBitmap != null) 1f else transitionAlphaAnim.value
        val blurBlend = blurBlendAnim.value
        if (bmpToRender != null && currentAlpha > 0.005f) {
            val snapAspectModifier = if (abs(activeSnapshotAspect - containerAspect) < 0.005f) {
                Modifier.fillMaxSize()
            } else if (containerAspect > activeSnapshotAspect) {
                Modifier
                    .fillMaxSize()
                    .aspectRatio(activeSnapshotAspect, matchHeightConstraintsFirst = true)
            } else {
                Modifier
                    .fillMaxSize()
                    .aspectRatio(activeSnapshotAspect, matchHeightConstraintsFirst = false)
            }
            val sharpImage = remember(bmpToRender) { bmpToRender.asImageBitmap() }
            val blurredImage = remember(blurBmpToRender) { blurBmpToRender?.asImageBitmap() }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = currentAlpha }
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = snapAspectModifier
                        .clipToBounds()
                        .graphicsLayer {
                            val s = snapScaleAnim.value
                            scaleX = s
                            scaleY = s
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = sharpImage,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        colorFilter = activeComposeColorFilter,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = if (blurredImage != null) (1f - blurBlend * currentAlpha).coerceIn(0f, 1f) else 1f
                            },
                    )
                    if (blurredImage != null && blurBlend > 0.01f) {
                        Image(
                            bitmap = blurredImage,
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            colorFilter = activeComposeColorFilter,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    alpha = (blurBlend * (0.45f + 0.55f * currentAlpha)).coerceIn(0f, 1f)
                                },
                        )
                    }
                    // Subtle neutral optical veil keeps rack-focus blur pull calm and natural
                    if (blurBlend > 0.01f) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.08f * blurBlend * currentAlpha)),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Generates a fast, silky-smooth soft-blurred preview frame via two-pass bilinear
 * downscale/upscale. Zero RenderScript/API 31 requirement and preserves exact aspect ratio.
 */
private fun createFastSoftBlur(src: Bitmap): Bitmap? {
    if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
    return runCatching {
        val longSide = maxOf(src.width, src.height)
        val midScale = (96f / longSide).coerceAtMost(1f)
        val midW = (src.width * midScale).roundToInt().coerceAtLeast(8)
        val midH = (src.height * midScale).roundToInt().coerceAtLeast(8)
        val tinyScale = (30f / longSide).coerceAtMost(1f)
        val tinyW = (src.width * tinyScale).roundToInt().coerceAtLeast(6)
        val tinyH = (src.height * tinyScale).roundToInt().coerceAtLeast(6)

        val mid = Bitmap.createScaledBitmap(src, midW, midH, true)
        val tiny = Bitmap.createScaledBitmap(mid, tinyW, tinyH, true)
        if (mid !== src && mid !== tiny) mid.recycle()

        val smooth = Bitmap.createScaledBitmap(tiny, midW * 2, midH * 2, true)
        if (tiny !== src && tiny !== smooth) tiny.recycle()

        // Slight soft pass for ultra-creamy gaussian-like defocus
        val out = Bitmap.createBitmap(smooth.width, smooth.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(smooth, 0f, 0f, paint)
        if (smooth !== out && smooth !== src) smooth.recycle()
        out
    }.getOrNull()
}

private fun captureSurfaceViewSnapshot(sv: SurfaceView?): Bitmap? {
    if (sv == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
    if (!sv.holder.surface.isValid || sv.width <= 0 || sv.height <= 0) return null
    return runCatching {
        val w = (sv.width / 2).coerceIn(160, 720)
        val h = (sv.height / 2).coerceIn(160, 1280)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var ok = false
        PixelCopy.request(
            sv,
            bmp,
            { result ->
                ok = (result == PixelCopy.SUCCESS)
                latch.countDown()
            },
            pixelCopyHandler,
        )
        latch.await(150L, TimeUnit.MILLISECONDS)
        if (ok) bmp else {
            bmp.recycle()
            null
        }
    }.getOrNull()
}

private fun captureFullResSurfaceViewSnapshot(sv: SurfaceView?): Bitmap? {
    if (sv == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
    if (!sv.holder.surface.isValid || sv.width <= 0 || sv.height <= 0) return null
    return runCatching {
        val w = sv.width.coerceIn(320, 1440)
        val h = sv.height.coerceIn(320, 1920)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var ok = false
        PixelCopy.request(
            sv,
            bmp,
            { result ->
                ok = (result == PixelCopy.SUCCESS)
                latch.countDown()
            },
            pixelCopyHandler,
        )
        latch.await(450L, TimeUnit.MILLISECONDS)
        if (ok) bmp else {
            bmp.recycle()
            null
        }
    }.getOrNull()
}

@Composable
private fun ViewfinderGridOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 1.dp.toPx()
        val lineColor = Color.White.copy(alpha = 0.24f)
        val thirdW = size.width / 3f
        val thirdH = size.height / 3f

        drawLine(lineColor, Offset(thirdW, 0f), Offset(thirdW, size.height), strokeWidth = stroke)
        drawLine(lineColor, Offset(thirdW * 2f, 0f), Offset(thirdW * 2f, size.height), strokeWidth = stroke)
        drawLine(lineColor, Offset(0f, thirdH), Offset(size.width, thirdH), strokeWidth = stroke)
        drawLine(lineColor, Offset(0f, thirdH * 2f), Offset(size.width, thirdH * 2f), strokeWidth = stroke)
    }
}

private fun computeSubjectBoxFraction(mask: LivePortraitMaskFrame?): Pair<Float, Float>? {
    if (mask == null || mask.presenceAlpha < 0.30f || mask.width <= 4 || mask.height <= 4) return null
    val bytes = mask.rgbaBytes
    val w = mask.width
    val h = mask.height
    if (bytes.size < w * h * 4) return null
    val step = 4
    val cols = (w + step - 1) / step
    val rows = (h + step - 1) / step
    val colCounts = IntArray(cols)
    val rowCounts = IntArray(rows)
    var totalHits = 0
    var y = 0
    var rIdx = 0
    while (y < h) {
        val rowOffset = y * w * 4
        var x = 0
        var cIdx = 0
        while (x < w) {
            // Foreground mask probability is stored in channel R (NOT alpha, which is always 255)
            val fg = bytes[rowOffset + x * 4].toInt() and 0xFF
            if (fg >= 150) {
                colCounts[cIdx]++
                rowCounts[rIdx]++
                totalHits++
            }
            x += step
            cIdx++
        }
        y += step
        rIdx++
    }
    if (totalHits < 12) return null
    val loTarget = (totalHits * 0.06f).roundToInt().coerceAtLeast(1)
    val hiTarget = (totalHits * 0.94f).roundToInt().coerceAtLeast(loTarget)
    var acc = 0
    var minC = 0
    var maxC = cols - 1
    var foundMin = false
    for (c in 0 until cols) {
        acc += colCounts[c]
        if (!foundMin && acc >= loTarget) {
            minC = c
            foundMin = true
        }
        if (acc >= hiTarget) {
            maxC = c
            break
        }
    }
    acc = 0
    var minR = 0
    var maxR = rows - 1
    foundMin = false
    for (r in 0 until rows) {
        acc += rowCounts[r]
        if (!foundMin && acc >= loTarget) {
            minR = r
            foundMin = true
        }
        if (acc >= hiTarget) {
            maxR = r
            break
        }
    }
    if (maxC <= minC || maxR <= minR) return null
    val fracW = ((maxC - minC).toFloat() / cols.coerceAtLeast(1).toFloat()).coerceIn(0.28f, 0.72f)
    val fracH = ((maxR - minR).toFloat() / rows.coerceAtLeast(1).toFloat()).coerceIn(0.24f, 0.62f)
    return fracW to fracH
}

@Composable
private fun MultiFaceOverlay(
    faces: List<SubjectBoxNorm>,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val lineColor = Color(0xFFF3EFE8).copy(alpha = 0.86f)
    val shadowColor = Color.Black.copy(alpha = 0.28f)
    Canvas(modifier = modifier) {
        val cw = size.width
        val ch = size.height
        if (cw <= 1f || ch <= 1f) return@Canvas
        val strokeMain = 1.35.dp.toPx()
        val strokeShadow = 2.6.dp.toPx()
        val minBoxPx = 28.dp.toPx()

        for (i in faces.indices) {
            val f = faces[i]
            val rawL = (f.left * cw).coerceIn(0f, cw)
            val rawT = (f.top * ch).coerceIn(0f, ch)
            val rawR = (f.right * cw).coerceIn(0f, cw)
            val rawB = (f.bottom * ch).coerceIn(0f, ch)
            val w = (rawR - rawL).coerceAtLeast(minBoxPx)
            val h = (rawB - rawT).coerceAtLeast(minBoxPx)
            val cx = (rawL + rawR) * 0.5f
            val cy = (rawT + rawB) * 0.5f
            val left = (cx - w * 0.5f).coerceIn(2f, (cw - w - 2f).coerceAtLeast(2f))
            val top = (cy - h * 0.5f).coerceIn(2f, (ch - h - 2f).coerceAtLeast(2f))
            val right = (left + w).coerceAtMost(cw - 2f)
            val bottom = (top + h).coerceAtMost(ch - 2f)
            val drawW = (right - left).coerceAtLeast(12f)
            val drawH = (bottom - top).coerceAtLeast(12f)
            val cornerR = (minOf(drawW, drawH) * 0.16f).coerceIn(6.dp.toPx(), 16.dp.toPx())
            val arm = (minOf(drawW, drawH) * 0.22f).coerceIn(9.dp.toPx(), 24.dp.toPx())
            val tint = if (i == 0 && faces.size > 1) accentColor.copy(alpha = 0.88f) else lineColor
            val arcSize = Size(cornerR * 2f, cornerR * 2f)

            fun drawCorner(startAngle: Float, ax: Float, ay: Float, l1s: Offset, l1e: Offset, l2s: Offset, l2e: Offset) {
                drawArc(shadowColor, startAngle, 90f, false, Offset(ax, ay), arcSize, style = Stroke(strokeShadow, cap = StrokeCap.Round))
                drawLine(shadowColor, l1s, l1e, strokeWidth = strokeShadow, cap = StrokeCap.Round)
                drawLine(shadowColor, l2s, l2e, strokeWidth = strokeShadow, cap = StrokeCap.Round)
                drawArc(tint, startAngle, 90f, false, Offset(ax, ay), arcSize, style = Stroke(strokeMain, cap = StrokeCap.Round))
                drawLine(tint, l1s, l1e, strokeWidth = strokeMain, cap = StrokeCap.Round)
                drawLine(tint, l2s, l2e, strokeWidth = strokeMain, cap = StrokeCap.Round)
            }

            // Whisper-soft interior wash + delicate corner brackets
            drawRoundRect(
                color = tint.copy(alpha = 0.03f),
                topLeft = Offset(left, top),
                size = Size(drawW, drawH),
                cornerRadius = CornerRadius(cornerR, cornerR),
            )
            drawCorner(180f, left, top, Offset(left + cornerR, top), Offset(left + cornerR + arm, top), Offset(left, top + cornerR), Offset(left, top + cornerR + arm))
            drawCorner(270f, right - cornerR * 2f, top, Offset(right - cornerR - arm, top), Offset(right - cornerR, top), Offset(right, top + cornerR), Offset(right, top + cornerR + arm))
            drawCorner(90f, left, bottom - cornerR * 2f, Offset(left + cornerR, bottom), Offset(left + cornerR + arm, bottom), Offset(left, bottom - cornerR - arm), Offset(left, bottom - cornerR))
            drawCorner(0f, right - cornerR * 2f, bottom - cornerR * 2f, Offset(right - cornerR - arm, bottom), Offset(right - cornerR, bottom), Offset(right, bottom - cornerR - arm), Offset(right, bottom - cornerR))
        }
    }
}

@Composable
private fun FocusReticleOverlay(
    reticle: FocusReticleState?,
    trackedSubjectBox: SubjectBoxNorm?,
    visible: Boolean,
    accentColor: Color,
    livePortraitMask: LivePortraitMaskFrame?,
    onExposureBiasChange: (Float) -> Unit,
    onExposureInteraction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val reticleId = reticle?.id ?: -1L
    var lastStableTrackedBox by remember { mutableStateOf<SubjectBoxNorm?>(null) }
    var lastTapReticle by remember { mutableStateOf<FocusReticleState?>(null) }
    if (trackedSubjectBox != null) {
        lastStableTrackedBox = trackedSubjectBox
    }
    if (reticle != null) {
        lastTapReticle = reticle
    }
    val effectiveTrackedBox = trackedSubjectBox ?: lastStableTrackedBox
    val effectiveReticle = reticle ?: lastTapReticle

    val overlayAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (visible) 160 else 280,
            easing = FastOutSlowInEasing,
        ),
        label = "focus_overlay_alpha",
    )

    // Only pulse gently when user explicitly taps to focus (never on live tracking updates)
    var scaleTarget by remember(reticleId) {
        mutableFloatStateOf(if (reticle != null) 1.10f else 1f)
    }
    var isDraggingEv by remember(reticleId) { mutableStateOf(false) }
    val latestOnEv by rememberUpdatedState(onExposureBiasChange)
    val latestOnInteract by rememberUpdatedState(onExposureInteraction)
    val latestEv by rememberUpdatedState(reticle?.exposureBiasEv ?: 0f)

    LaunchedEffect(reticleId) {
        scaleTarget = 1f
    }
    val scale by animateFloatAsState(
        targetValue = scaleTarget,
        animationSpec = spring(dampingRatio = 0.84f, stiffness = 280f),
        label = "soft_focus_frame_scale",
    )

    val subjectFraction = remember(reticleId, livePortraitMask?.width, livePortraitMask?.height, livePortraitMask?.presenceAlpha) {
        computeSubjectBoxFraction(livePortraitMask)
    }

    // Smoothly track & resize around the subject box without snapping on transient drops
    val trackLeft by animateFloatAsState(
        targetValue = effectiveTrackedBox?.left ?: 0.3f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 260f),
        label = "track_left",
    )
    val trackTop by animateFloatAsState(
        targetValue = effectiveTrackedBox?.top ?: 0.3f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 260f),
        label = "track_top",
    )
    val trackRight by animateFloatAsState(
        targetValue = effectiveTrackedBox?.right ?: 0.7f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 260f),
        label = "track_right",
    )
    val trackBottom by animateFloatAsState(
        targetValue = effectiveTrackedBox?.bottom ?: 0.7f,
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 260f),
        label = "track_bottom",
    )

    if (overlayAlpha <= 0.01f && !visible) return

    BoxWithConstraints(
        modifier = modifier.graphicsLayer { alpha = overlayAlpha },
    ) {
        val containerW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val containerH = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        val useTrackedBounds = effectiveTrackedBox != null &&
            (reticle == null || effectiveTrackedBox.isFace || (trackedSubjectBox != null && !reticle.isLocked))
        val frameLeft: Float
        val frameTop: Float
        val frameW: Float
        val frameH: Float
        val clampedCx: Float
        val clampedCy: Float

        if (useTrackedBounds) {
            val rawW = ((trackRight - trackLeft) * containerW).coerceIn(
                with(density) { 88.dp.toPx() },
                containerW * 0.88f,
            )
            val rawH = ((trackBottom - trackTop) * containerH).coerceIn(
                with(density) { 96.dp.toPx() },
                containerH * 0.82f,
            )
            clampedCx = (((trackLeft + trackRight) * 0.5f) * containerW)
                .coerceIn(rawW * 0.5f + 8f, (containerW - rawW * 0.5f - 8f).coerceAtLeast(rawW * 0.5f + 8f))
            clampedCy = (((trackTop + trackBottom) * 0.5f) * containerH)
                .coerceIn(rawH * 0.5f + 8f, (containerH - rawH * 0.5f - 8f).coerceAtLeast(rawH * 0.5f + 8f))
            frameW = rawW * scale
            frameH = rawH * scale
            frameLeft = clampedCx - frameW * 0.5f
            frameTop = clampedCy - frameH * 0.5f
        } else {
            val baseW = with(density) {
                if (subjectFraction != null) {
                    (containerW * subjectFraction.first).coerceIn(116.dp.toPx(), 236.dp.toPx())
                } else {
                    124.dp.toPx()
                }
            }
            val baseH = with(density) {
                if (subjectFraction != null) {
                    (containerH * subjectFraction.second).coerceIn(124.dp.toPx(), 264.dp.toPx())
                } else {
                    124.dp.toPx()
                }
            }
            frameW = baseW * scale
            frameH = baseH * scale
            val halfW = frameW * 0.5f
            val halfH = frameH * 0.5f
            clampedCx = (effectiveReticle?.xPx ?: (containerW * 0.5f)).coerceIn(halfW * 0.55f, containerW - halfW * 0.55f)
            clampedCy = (effectiveReticle?.yPx ?: (containerH * 0.45f)).coerceIn(halfH * 0.55f, containerH - halfH * 0.55f)
            frameLeft = clampedCx - halfW
            frameTop = clampedCy - halfH
        }

        val isLocked = reticle?.isLocked == true || (useTrackedBounds && trackedSubjectBox != null)
        // Soft, understated Leica ivory / champagne tones (never harsh or neon)
        val bracketColor = if (isLocked) {
            accentColor.copy(alpha = 0.86f)
        } else {
            Color(0xFFECE9E2).copy(alpha = 0.80f)
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val right = frameLeft + frameW
            val bottom = frameTop + frameH
            val cornerR = (minOf(frameW, frameH) * 0.14f).coerceIn(10.dp.toPx(), 20.dp.toPx())
            val armLen = (minOf(frameW, frameH) * 0.22f).coerceIn(16.dp.toPx(), 34.dp.toPx())
            val softStroke = 1.5.dp.toPx()
            val shadowStroke = 2.8.dp.toPx()
            val shadowColor = Color.Black.copy(alpha = 0.24f)

            // Whisper-soft translucent rounded wash around the subject
            drawRoundRect(
                color = Color(0xFFECE9E2).copy(alpha = if (isLocked) 0.045f else 0.025f),
                topLeft = Offset(frameLeft, frameTop),
                size = Size(frameW, frameH),
                cornerRadius = CornerRadius(cornerR, cornerR),
            )

            // Very delicate outer hairline frame so the whole subject contour feels embraced
            drawRoundRect(
                color = bracketColor.copy(alpha = 0.22f),
                topLeft = Offset(frameLeft, frameTop),
                size = Size(frameW, frameH),
                cornerRadius = CornerRadius(cornerR, cornerR),
                style = Stroke(width = 0.75.dp.toPx()),
            )

            // Soft rounded L-shaped corner brackets hugging the subject
            fun drawSoftCornerArc(
                startAngle: Float,
                arcLeft: Float,
                arcTop: Float,
                line1Start: Offset,
                line1End: Offset,
                line2Start: Offset,
                line2End: Offset,
            ) {
                val arcSize = Size(cornerR * 2f, cornerR * 2f)
                drawArc(
                    color = shadowColor,
                    startAngle = startAngle,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(arcLeft, arcTop),
                    size = arcSize,
                    style = Stroke(width = shadowStroke, cap = StrokeCap.Round),
                )
                drawLine(shadowColor, line1Start, line1End, strokeWidth = shadowStroke, cap = StrokeCap.Round)
                drawLine(shadowColor, line2Start, line2End, strokeWidth = shadowStroke, cap = StrokeCap.Round)

                drawArc(
                    color = bracketColor,
                    startAngle = startAngle,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(arcLeft, arcTop),
                    size = arcSize,
                    style = Stroke(width = softStroke, cap = StrokeCap.Round),
                )
                drawLine(bracketColor, line1Start, line1End, strokeWidth = softStroke, cap = StrokeCap.Round)
                drawLine(bracketColor, line2Start, line2End, strokeWidth = softStroke, cap = StrokeCap.Round)
            }

            // Top-left
            drawSoftCornerArc(
                startAngle = 180f,
                arcLeft = frameLeft,
                arcTop = frameTop,
                line1Start = Offset(frameLeft + cornerR, frameTop),
                line1End = Offset(frameLeft + cornerR + armLen, frameTop),
                line2Start = Offset(frameLeft, frameTop + cornerR),
                line2End = Offset(frameLeft, frameTop + cornerR + armLen),
            )
            // Top-right
            drawSoftCornerArc(
                startAngle = 270f,
                arcLeft = right - cornerR * 2f,
                arcTop = frameTop,
                line1Start = Offset(right - cornerR - armLen, frameTop),
                line1End = Offset(right - cornerR, frameTop),
                line2Start = Offset(right, frameTop + cornerR),
                line2End = Offset(right, frameTop + cornerR + armLen),
            )
            // Bottom-left
            drawSoftCornerArc(
                startAngle = 90f,
                arcLeft = frameLeft,
                arcTop = bottom - cornerR * 2f,
                line1Start = Offset(frameLeft + cornerR, bottom),
                line1End = Offset(frameLeft + cornerR + armLen, bottom),
                line2Start = Offset(frameLeft, bottom - cornerR - armLen),
                line2End = Offset(frameLeft, bottom - cornerR),
            )
            // Bottom-right
            drawSoftCornerArc(
                startAngle = 0f,
                arcLeft = right - cornerR * 2f,
                arcTop = bottom - cornerR * 2f,
                line1Start = Offset(right - cornerR - armLen, bottom),
                line1End = Offset(right - cornerR, bottom),
                line2Start = Offset(right, bottom - cornerR - armLen),
                line2End = Offset(right, bottom - cornerR),
            )

            // Subtle center dot only on manual tap focus
            if (reticle != null && !useTrackedBounds) {
                drawCircle(
                    color = bracketColor.copy(alpha = 0.72f),
                    radius = 2.1.dp.toPx(),
                    center = Offset(clampedCx, clampedCy),
                )
            }
        }

        // Adjacent MIUI / Leica Vertical Sun Exposure (EV) Slider (shown when user tapped to focus)
        if (reticle != null) {
            val halfW = frameW * 0.5f
            val trackHeightDp = 128.dp
            val trackHeightPx = with(density) { trackHeightDp.toPx() }
            val sliderOffsetPx = with(density) { 16.dp.toPx() }
            val sliderWidthPx = with(density) { 48.dp.toPx() }
            val placeLeft = clampedCx + halfW + sliderOffsetPx + sliderWidthPx > containerW
            val sliderX = if (placeLeft) {
                (clampedCx - halfW - sliderOffsetPx - sliderWidthPx).coerceAtLeast(with(density) { 6.dp.toPx() })
            } else {
                (clampedCx + halfW + sliderOffsetPx).coerceAtMost(containerW - sliderWidthPx - with(density) { 6.dp.toPx() })
            }
            val sliderTopY = (clampedCy - trackHeightPx / 2f)
                .coerceIn(
                    with(density) { 80.dp.toPx() },
                    (containerH - trackHeightPx - with(density) { 180.dp.toPx() }).coerceAtLeast(with(density) { 80.dp.toPx() }),
                )

            val evNorm = ((-reticle.exposureBiasEv + 2.0f) / 4.0f).coerceIn(0f, 1f)
            val sunColor = if (isDraggingEv || abs(reticle.exposureBiasEv) > 0.05f) {
                accentColor.copy(alpha = 0.94f)
            } else {
                Color(0xFFECE9E2).copy(alpha = 0.90f)
            }

            Box(
                modifier = Modifier
                    .offset { IntOffset(sliderX.roundToInt(), sliderTopY.roundToInt()) }
                    .width(48.dp)
                    .height(trackHeightDp)
                    .pointerInput(reticle.id) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                isDraggingEv = true
                                latestOnInteract()
                            },
                            onDragEnd = { isDraggingEv = false },
                            onDragCancel = { isDraggingEv = false },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaEv = (-dragAmount / trackHeightPx) * 4.0f
                                latestOnEv((latestEv + deltaEv).coerceIn(-2.0f, 2.0f))
                            },
                        )
                    },
                contentAlignment = Alignment.TopCenter,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cx = size.width / 2f
                    val padY = 12.dp.toPx()
                    val usableH = size.height - padY * 2f
                    val sunY = padY + evNorm * usableH
                    val gap = 14.dp.toPx()

                    if (sunY - gap > padY) {
                        drawLine(
                            color = Color.Black.copy(alpha = 0.28f),
                            start = Offset(cx + 0.6f, padY),
                            end = Offset(cx + 0.6f, sunY - gap),
                            strokeWidth = 2.0.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = sunColor.copy(alpha = 0.68f),
                            start = Offset(cx, padY),
                            end = Offset(cx, sunY - gap),
                            strokeWidth = 1.3.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                    if (sunY + gap < size.height - padY) {
                        drawLine(
                            color = Color.Black.copy(alpha = 0.28f),
                            start = Offset(cx + 0.6f, sunY + gap),
                            end = Offset(cx + 0.6f, size.height - padY),
                            strokeWidth = 2.0.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = Color.White.copy(alpha = 0.38f),
                            start = Offset(cx, sunY + gap),
                            end = Offset(cx, size.height - padY),
                            strokeWidth = 1.1.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }

                val padYPx = with(density) { 12.dp.toPx() }
                val usableHPx = trackHeightPx - padYPx * 2f
                val sunOffsetY = padYPx + evNorm * usableHPx - with(density) { 11.dp.toPx() }
                Box(
                    modifier = Modifier
                        .offset { IntOffset(0, sunOffsetY.roundToInt()) }
                        .size(22.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WbSunny,
                        contentDescription = "Luminosité exposition",
                        tint = sunColor,
                        modifier = Modifier.size(18.dp),
                    )
                }

                if (isDraggingEv || abs(reticle.exposureBiasEv) >= 0.08f) {
                    val sign = if (reticle.exposureBiasEv > 0f) "+" else ""
                    Text(
                        text = String.format(Locale.US, "%s%.1f", sign, reticle.exposureBiasEv),
                        color = sunColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        style = TextStyle(
                            fontFeatureSettings = "tnum",
                            shadow = Shadow(Color.Black.copy(alpha = 0.75f), Offset(0f, 1f), 4f),
                        ),
                        modifier = Modifier.offset(y = (-16).dp),
                    )
                }
            }
        }
    }
}

private fun configureTextureTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    previewSize: CameraSize?,
    displayRotation: Int,
) {
    if (viewWidth <= 0 || viewHeight <= 0 || previewSize == null || previewSize.height <= 0 || previewSize.width <= 0) return
    val matrix = Matrix()
    val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
    val centerX = viewRect.centerX()
    val centerY = viewRect.centerY()

    if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
        val scale = maxOf(
            viewHeight.toFloat() / previewSize.height.toFloat(),
            viewWidth.toFloat() / previewSize.width.toFloat(),
        )
        matrix.postScale(scale, scale, centerX, centerY)
        matrix.postRotate(90f * (displayRotation - 2), centerX, centerY)
    } else {
        // Portrait orientation (ROTATION_0 / ROTATION_180): exact CenterCrop preserving 1:1 pixel ratio
        val bufferPortraitAspect = previewSize.height.toFloat() / previewSize.width.toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        if (abs(bufferPortraitAspect - viewAspect) > 0.008f) {
            val scaleX = if (bufferPortraitAspect > viewAspect) bufferPortraitAspect / viewAspect else 1f
            val scaleY = if (bufferPortraitAspect < viewAspect) viewAspect / bufferPortraitAspect else 1f
            matrix.setScale(scaleX, scaleY, centerX, centerY)
        }
        if (displayRotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
    }
    textureView.setTransform(matrix)
}

private fun mapTapToSensorNormalized(
    nx: Float,
    ny: Float,
    facing: CameraFacingKind,
    displayRotation: Int,
): Pair<Float, Float> {
    val (rx, ry) = when (displayRotation) {
        Surface.ROTATION_0 -> ny to (1f - nx)
        Surface.ROTATION_90 -> nx to ny
        Surface.ROTATION_180 -> (1f - ny) to nx
        Surface.ROTATION_270 -> (1f - nx) to (1f - ny)
        else -> ny to (1f - nx)
    }
    return if (facing == CameraFacingKind.FRONT) {
        (1f - rx).coerceIn(0f, 1f) to ry.coerceIn(0f, 1f)
    } else {
        rx.coerceIn(0f, 1f) to ry.coerceIn(0f, 1f)
    }
}

@Suppress("DEPRECATION")
fun currentDisplayRotation(context: Context): Int {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { context.display.rotation }.getOrNull() ?: Surface.ROTATION_0
    } else {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }
}

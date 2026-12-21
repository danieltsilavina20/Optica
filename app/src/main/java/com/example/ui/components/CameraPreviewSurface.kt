package com.example.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.camera.FocusReticleState
import com.example.camera.LivePortraitMaskFrame
import com.example.camera.PreviewSurfaceHandle
import com.example.camera.PreviewSurfaceInput
import com.example.camera.model.CameraFacingKind
import com.example.camera.model.CameraSize
import com.example.camera.model.OpticaAspectRatio
import com.example.camera.model.OpticaCameraMode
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
    onPinchZoomScale: (Float) -> Unit = {},
    onRegisterSnapshotProvider: ((() -> Bitmap?) -> Unit) = {},
    yuvFallbackBitmap: Bitmap? = null,
    livePortraitMaskFlow: StateFlow<LivePortraitMaskFrame?>? = null,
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

    LaunchedEffect(surfaceKey, useSurfaceView, previewSize, displayRotation, textureViewRef, aspectRatio, cameraMode) {
        if (useSurfaceView || cameraMode == OpticaCameraMode.PORTRAIT) return@LaunchedEffect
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

        // Natural optical rack-focus pull state: masks physical sensor handovers as a smooth
        // lens focus breathing / defocus pull instead of a hard cut or flying card.
        var activeTransitionBmp by remember { mutableStateOf<Bitmap?>(null) }
        var activeAnchorZoom by remember { mutableFloatStateOf(1.0f) }
        var activeIsZoomHandover by remember { mutableStateOf(false) }
        val transitionAlphaAnim = remember { Animatable(0f) }
        val rackBlurAnim = remember { Animatable(0f) }

        LaunchedEffect(transitionBitmap, isZoomHandoverActive) {
            if (transitionBitmap != null) {
                activeTransitionBmp = transitionBitmap
                activeAnchorZoom = transitionAnchorZoom.coerceAtLeast(0.05f)
                activeIsZoomHandover = isZoomHandoverActive
                transitionAlphaAnim.snapTo(1f)
                val targetBlur = if (isZoomHandoverActive) 20f else 14f
                rackBlurAnim.animateTo(
                    targetValue = targetBlur,
                    animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing),
                )
            } else if (activeTransitionBmp != null) {
                // Smoothly cross-dissolve outgoing defocused frame into incoming lens while pulling
                // focus cleanly back to tack-sharp (zero cut, zero black flash).
                launch {
                    transitionAlphaAnim.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    )
                    activeTransitionBmp = null
                    activeIsZoomHandover = false
                }
                rackBlurAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                )
            } else if (rackBlurAnim.value > 0.01f) {
                rackBlurAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
                )
            }
        }

        val currentRackBlurDp = rackBlurAnim.value
        val rackProgress = (currentRackBlurDp / 20f).coerceIn(0f, 1f)
        val opticalBreathingScale = 1.0f + (rackProgress * 0.032f)
        val supportsHardwareBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val liveSurfaceModifier = if (supportsHardwareBlur && currentRackBlurDp > 0.4f) {
            Modifier
                .fillMaxSize()
                .blur(radius = (currentRackBlurDp * 0.65f).dp)
        } else {
            Modifier.fillMaxSize()
        }

        Box(
            modifier = frameModifier
                .clipToBounds()
                .background(Color.Black)
                .graphicsLayer {
                    val baseScale = if (macroBridgeScale > 1.001f) macroBridgeScale else 1.0f
                    scaleX = baseScale * opticalBreathingScale
                    scaleY = baseScale * opticalBreathingScale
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
                } else if (cameraMode == OpticaCameraMode.PORTRAIT) {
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
                                    if (w > 0 && h > 0) {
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
                                        configureTextureTransform(
                                            this@apply,
                                            width,
                                            height,
                                            latestPreviewSize,
                                            latestDisplayRotation,
                                        )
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
                                        configureTextureTransform(
                                            this@apply,
                                            width,
                                            height,
                                            latestPreviewSize,
                                            latestDisplayRotation,
                                        )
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
                            if (tv.width > 0 && tv.height > 0 && previewSize != null) {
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
                    modifier = liveSurfaceModifier,
                )
            }

            val liveAnchor = if (transitionBitmap != null) transitionAnchorZoom.coerceAtLeast(0.05f) else activeAnchorZoom
            val liveHandover = if (transitionBitmap != null) isZoomHandoverActive else activeIsZoomHandover
            val lockedTransitionScale = if (liveHandover && liveAnchor > 0.05f) {
                (currentGlobalZoom / liveAnchor).coerceIn(0.75f, 1.55f)
            } else {
                1.0f
            }

            val bmpToRender = transitionBitmap ?: activeTransitionBmp
            val currentAlpha = if (transitionBitmap != null) 1f else transitionAlphaAnim.value
            if (bmpToRender != null && currentAlpha > 0.005f) {
                val transImage = remember(bmpToRender) { bmpToRender.asImageBitmap() }
                val snapModifier = if (supportsHardwareBlur && currentRackBlurDp > 0.4f) {
                    Modifier
                        .fillMaxSize()
                        .blur(radius = currentRackBlurDp.dp)
                } else {
                    Modifier.fillMaxSize()
                }
                Image(
                    bitmap = transImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = snapModifier
                        .graphicsLayer {
                            alpha = currentAlpha
                            scaleX = lockedTransitionScale
                            scaleY = lockedTransitionScale
                        },
                )
            }

            // Soft optical exposure veil during rack-focus handover (graceful on every API level)
            if (rackProgress > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Color.Black.copy(
                                alpha = (if (supportsHardwareBlur) 0.08f else 0.16f) * rackProgress,
                            ),
                        ),
                )
            }

            if (showGrid) {
                ViewfinderGridOverlay(modifier = Modifier.fillMaxSize())
            }

            if (focusReticle != null) {
                FocusReticleOverlay(
                    reticle = focusReticle,
                    accentColor = MaterialTheme.colorScheme.primary,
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
    }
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

@Composable
private fun FocusReticleOverlay(
    reticle: FocusReticleState,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    var scaleTarget by remember(reticle.id) { mutableFloatStateOf(1.35f) }
    LaunchedEffect(reticle.id) {
        scaleTarget = 1f
    }
    val scale by animateFloatAsState(
        targetValue = scaleTarget,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 420f),
        label = "focus_reticle_scale",
    )

    Canvas(modifier = modifier) {
        val half = 28.dp.toPx() * scale
        val stroke = 1.6.dp.toPx()
        val tick = 5.dp.toPx()
        val cornerRadius = 6.dp.toPx()
        val left = reticle.xPx - half
        val top = reticle.yPx - half
        val boxSize = half * 2f

        drawRoundRect(
            color = accentColor,
            topLeft = Offset(left, top),
            size = androidx.compose.ui.geometry.Size(boxSize, boxSize),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerRadius, cornerRadius),
            style = Stroke(width = stroke),
        )
        drawLine(accentColor, Offset(reticle.xPx, top), Offset(reticle.xPx, top + tick), strokeWidth = stroke)
        drawLine(accentColor, Offset(reticle.xPx, top + boxSize), Offset(reticle.xPx, top + boxSize - tick), strokeWidth = stroke)
        drawLine(accentColor, Offset(left, reticle.yPx), Offset(left + tick, reticle.yPx), strokeWidth = stroke)
        drawLine(accentColor, Offset(left + boxSize, reticle.yPx), Offset(left + boxSize - tick, reticle.yPx), strokeWidth = stroke)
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

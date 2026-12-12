package com.privateassistant.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.ImageFormat
import android.net.Uri
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.privateassistant.app.R
import com.privateassistant.platform.scanner.ScanPage
import com.privateassistant.platform.scanner.ScanProcessor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay

/** Permission is requested only after tapping Allow in the unlocked scanner. */
@Composable
internal fun ScanCamera(remainingBytes: Int, pageNumber: Int, onCapture: (ScanPage) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    fun canUseCamera() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(canUseCamera()) }
    var denied by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        denied = !it
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) granted = canUseCamera()
            resumed = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    var failed by remember { mutableStateOf(false) }
    if (!granted || failed) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            AppIcon(R.drawable.ic_scan, null, Modifier.size(54.dp))
            Text(stringResource(when {
                !granted && denied -> R.string.scanner_denied
                !granted -> R.string.scanner_permission_body
                else -> R.string.scanner_camera_failed
            }), textAlign = TextAlign.Center)
            Button(onClick = {
                if (granted) failed = false else permission.launch(Manifest.permission.CAMERA)
            }) {
                Text(stringResource(if (granted) R.string.retry else R.string.scanner_allow))
            }
            if (!granted && denied) {
                TextButton(onClick = {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null))
                    runCatching { context.startActivity(intent) }
                }) { Text(stringResource(R.string.scanner_settings)) }
            }
            Text(stringResource(R.string.scanner_private), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    } else if (resumed) {
        LiveCamera(remainingBytes, pageNumber, onCapture, onFailure = { failed = true })
    }
}

@Composable
private fun LiveCamera(remainingBytes: Int, pageNumber: Int, onCapture: (ScanPage) -> Unit, onFailure: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val preview = remember(context) {
        PreviewView(context).apply {
            isSaveEnabled = false
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    val capture by rememberUpdatedState(onCapture)
    val live = remember(preview, owner) { AtomicBoolean(true) }
    var streaming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<Int?>(null) }
    DisposableEffect(preview, owner) {
        val observer = Observer<PreviewView.StreamState> { streaming = it == PreviewView.StreamState.STREAMING }
        var boundCamera: LifecycleCameraController? = null
        try {
            val camera = LifecycleCameraController(context)
            boundCamera = camera
            camera.setEnabledUseCases(CameraController.IMAGE_CAPTURE)
            camera.cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            camera.isTapToFocusEnabled = true
            camera.imageCaptureMode = ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            camera.imageCaptureResolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(2048, 1536),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .setResolutionFilter { sizes, _ -> sizes.filter { it.width.toLong() * it.height <= ScanProcessor.MAX_WORKING_PIXELS } }
                .build()
            preview.previewStreamState.observe(owner, observer)
            preview.controller = camera
            camera.bindToLifecycle(owner)
        } catch (_: RuntimeException) {
            onFailure()
        }
        onDispose {
            live.set(false)
            preview.previewStreamState.removeObserver(observer)
            preview.controller = null
            boundCamera?.unbind()
        }
    }
    LaunchedEffect(streaming) {
        if (!streaming) {
            delay(12_000)
            if (!streaming && live.get()) onFailure()
        }
    }
    LaunchedEffect(busy) {
        if (busy) {
            // Some vendor drivers stop responding without reporting an ImageCapture error.
            delay(20_000)
            if (busy && live.getAndSet(false)) onFailure()
        }
    }
    val shutterLabel = stringResource(R.string.scanner_shutter, pageNumber)
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(factory = { preview }, modifier = Modifier.aspectRatio(if (isLandscape) 4f / 3f else 3f / 4f))
            if (!streaming) CircularProgressIndicator(color = Color.White)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(shutterLabel, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(message ?: R.string.scanner_guide), style = MaterialTheme.typography.bodyMedium,
                    color = if (message == null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.scanner_limits, ScanProcessor.MAX_PAGES,
                    ScanProcessor.MAX_INPUT_BYTES / (1024 * 1024)), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val tint = MaterialTheme.colorScheme.primary
            IconButton(enabled = streaming && !busy,
                modifier = Modifier.size(72.dp).border(3.dp, tint, CircleShape)
                    .semantics { contentDescription = shutterLabel },
                onClick = {
                    val camera = preview.controller ?: return@IconButton
                    if (busy || !live.get()) return@IconButton
                    busy = true
                    message = null
                    val main = ContextCompat.getMainExecutor(context)
                    fun finish(page: ScanPage?, failure: Int) {
                        main.execute {
                            if (live.get()) busy = false
                            if (live.get() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                if (page == null) message = failure else capture(page)
                            } else page?.jpeg?.fill(0)
                        }
                    }
                    try {
                        camera.takePicture(Dispatchers.IO.asExecutor(), object : ImageCapture.OnImageCapturedCallback() {
                            override fun onError(exception: ImageCaptureException) {
                                finish(null, R.string.scanner_capture_failed)
                            }

                            override fun onCaptureSuccess(image: ImageProxy) {
                                var failure = R.string.scanner_capture_failed
                                val page = try {
                                    if (!live.get()) return
                                    require(image.format == ImageFormat.JPEG)
                                    val plane = image.planes.single().buffer.duplicate().apply { rewind() }
                                    if (plane.remaining() > minOf(ScanProcessor.MAX_JPEG_BYTES, remainingBytes)) {
                                        failure = R.string.scanner_capacity
                                        null
                                    } else {
                                        // Some devices include zero padding after the JPEG end marker.
                                        // Leave marker validation to the bounded image decoder.
                                        var end = plane.limit()
                                        while (end > 0 && plane.get(end - 1) == 0.toByte()) end--
                                        require(end >= 4)
                                        plane.limit(end)
                                        val jpeg = ByteArray(plane.remaining())
                                        plane.get(jpeg)
                                        ScanPage(jpeg, image.imageInfo.rotationDegrees)
                                    }
                                } catch (_: RuntimeException) {
                                    null
                                } catch (_: OutOfMemoryError) {
                                    failure = R.string.scanner_capacity
                                    null
                                } finally {
                                    image.close()
                                }
                                finish(page, failure)
                            }
                        })
                    } catch (_: RuntimeException) {
                        finish(null, R.string.scanner_capture_failed)
                    }
                }) {
                if (busy) CircularProgressIndicator()
                else Box(Modifier.size(56.dp).background(tint.copy(alpha = if (streaming) 1f else 0.35f), CircleShape))
            }
        }
    }
}

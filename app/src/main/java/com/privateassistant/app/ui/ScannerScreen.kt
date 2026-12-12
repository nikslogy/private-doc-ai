package com.privateassistant.app.ui

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.privateassistant.app.R
import com.privateassistant.core.scanner.ScanQuad
import com.privateassistant.platform.scanner.ScanFilter
import com.privateassistant.platform.scanner.ScanPage
import com.privateassistant.platform.scanner.ScanProcessor
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/** A decoder may still be reading the JPEG after the UI releases its ownership on lock. */
internal class ScanFrame(capture: ScanPage) {
    var page by mutableStateOf(capture)
        private set
    private val bytes = capture.jpeg
    private var references = 1

    fun edit(updated: ScanPage) {
        check(updated.jpeg === bytes)
        page = updated
    }

    @Synchronized fun retain() {
        check(references > 0)
        references++
    }

    @Synchronized fun release() {
        check(references > 0)
        if (--references == 0) bytes.fill(0)
    }
}

/** Held by the vault save job until it completes, including cancellation before first dispatch. */
internal class ScanBatch(val pages: List<ScanPage>, private val release: () -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    override fun close() {
        if (closed.compareAndSet(false, true)) release()
    }
}

internal fun List<ScanFrame>.acquireBatch(): ScanBatch {
    val frames = toList()
    val snapshot = frames.map { it.page }
    frames.forEach { it.retain() }
    return ScanBatch(snapshot) { frames.forEach { it.release() } }
}

private enum class ScanStage { CAPTURE, CROP, REVIEW }
private enum class ScanDialog { DELETE, DISCARD, SAVE }

/** All changes are transient until the user confirms the PDF name and destination. */
@Composable
internal fun ScannerScreen(
    saving: Boolean,
    onSave: (String, ScanBatch) -> Unit,
    onClose: () -> Unit,
    onLock: () -> Unit,
) {
    // Keep the current display rotation for this short capture session on devices that allow
    // it. Entering split-screen or another forced recreation still follows the normal vault lock.
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        val prior = activity?.requestedOrientation
        val lockOrientation = activity != null && !activity.isInMultiWindowMode &&
            prior != ActivityInfo.SCREEN_ORIENTATION_LOCKED
        if (lockOrientation) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        onDispose {
            if (lockOrientation && activity != null && prior != null && !activity.isDestroyed &&
                !activity.isChangingConfigurations && activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED) {
                activity.requestedOrientation = prior
            }
        }
    }
    val frames = remember { mutableStateListOf<ScanFrame>() }
    var index by remember { mutableIntStateOf(0) }
    var stage by remember { mutableStateOf(ScanStage.CAPTURE) }
    var dialog by remember { mutableStateOf<ScanDialog?>(null) }
    var draft by remember { mutableStateOf(ScanQuad.FULL) }
    val timestamp = remember { LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss")) }
    val initialName = stringResource(R.string.scanner_name, timestamp)
    var name by remember { mutableStateOf(initialName) }
    val remaining = ScanProcessor.MAX_INPUT_BYTES - frames.sumOf { it.page.jpeg.size }
    val frame = frames.getOrNull(index)
    DisposableEffect(frames) {
        onDispose { frames.forEach { it.release() } }
    }

    fun back() {
        if (saving) return
        when {
            frames.isEmpty() -> onClose()
            stage != ScanStage.REVIEW -> stage = ScanStage.REVIEW
            else -> dialog = ScanDialog.DISCARD
        }
    }
    fun move(delta: Int) {
        val target = index + delta
        if (target in frames.indices) {
            frames.add(target, frames.removeAt(index))
            index = target
        }
    }

    BackHandler { back() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back, enabled = !saving) { AppIcon(R.drawable.ic_back, R.string.back) }
            Text(stringResource(when (stage) {
                ScanStage.CAPTURE -> R.string.scanner_title
                ScanStage.CROP -> R.string.scanner_crop_title
                ScanStage.REVIEW -> R.string.scanner_review_title
            }), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (frame != null && stage != ScanStage.CAPTURE && !saving) {
                PageMenu(index, frames.size, ::move) { dialog = ScanDialog.DELETE }
            }
            IconButton(onClick = onLock) { AppIcon(R.drawable.ic_lock, R.string.lock_vault) }
        }
        if (saving) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.scanner_saving))
                }
            }
        } else if (stage == ScanStage.CAPTURE) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                ScanCamera(remaining, frames.size + 1) { capture ->
                    frames.add(ScanFrame(capture))
                    index = frames.lastIndex
                    draft = capture.quad
                    stage = ScanStage.CROP
                }
            }
        } else if (frame != null) {
            val page = frame.page
            val crop = stage == ScanStage.CROP
            var image by remember(page, crop) { mutableStateOf<Bitmap?>(null) }
            var failed by remember(page, crop) { mutableStateOf(false) }
            LaunchedEffect(page, crop) {
                frame.retain()
                try {
                    image = if (crop) ScanProcessor.sourcePreview(page.jpeg, page.rotationDegrees)
                        else ScanProcessor.preview(page)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                } finally {
                    frame.release()
                }
            }
            // Drawn bitmaps may still be referenced by RenderThread. Release the UI reference
            // instead of forcing recycle() while a draw command can still be in flight.
            Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center) {
                val preview = image
                when {
                    preview != null -> ScanCanvas(preview, if (crop) draft else null) { draft = it }
                    failed -> Text(stringResource(R.string.scanner_preview_failed), Modifier.padding(20.dp),
                        textAlign = TextAlign.Center)
                    else -> CircularProgressIndicator()
                }
            }
            if (crop) {
                Text(stringResource(R.string.scanner_crop_hint), Modifier.fillMaxWidth().padding(10.dp),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { draft = ScanQuad.FULL }) { Text(stringResource(R.string.scanner_full)) }
                    Button(enabled = image != null, onClick = {
                        frame.edit(page.copy(quad = draft))
                        stage = ScanStage.REVIEW
                    }) { Text(stringResource(R.string.scanner_apply)) }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = index > 0, onClick = { index-- }) {
                        AppIcon(R.drawable.ic_back, R.string.preview_previous)
                    }
                    Text(stringResource(R.string.preview_page_of, index + 1, frames.size),
                        style = MaterialTheme.typography.labelLarge)
                    IconButton(enabled = index < frames.lastIndex, onClick = { index++ }) {
                        AppIcon(R.drawable.ic_chevron, R.string.preview_next)
                    }
                    IconButton(onClick = { draft = page.quad; stage = ScanStage.CROP }) {
                        AppIcon(R.drawable.ic_crop, R.string.scanner_crop)
                    }
                    IconButton(onClick = { frame.edit(page.copy(quarterTurns = (page.quarterTurns + 1) % 4)) }) {
                        AppIcon(R.drawable.ic_rotate, R.string.scanner_rotate)
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    ScanFilter.entries.forEach { filter ->
                        FilterChip(selected = page.filter == filter, onClick = { frame.edit(page.copy(filter = filter)) },
                            label = { Text(stringResource(when (filter) {
                                ScanFilter.COLOR -> R.string.scanner_color
                                ScanFilter.GRAYSCALE -> R.string.scanner_grey
                                ScanFilter.BLACK_WHITE -> R.string.scanner_bw
                            })) })
                    }
                }
                Text(stringResource(R.string.scanner_unsaved), Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { stage = ScanStage.CAPTURE }, modifier = Modifier.weight(1f),
                        enabled = frames.size < ScanProcessor.MAX_PAGES && remaining > 0) {
                        AppIcon(R.drawable.ic_add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.scanner_add))
                    }
                    Button(onClick = { dialog = ScanDialog.SAVE }, enabled = image != null, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.scanner_save))
                    }
                }
            }
        }
    }

    val active = dialog ?: return
    val cleanName = name.trim().let { if (it.endsWith(".pdf", ignoreCase = true)) it.dropLast(4).trim() else it }
    AlertDialog(
        onDismissRequest = { dialog = null },
        title = { Text(when (active) {
            ScanDialog.SAVE -> stringResource(R.string.scanner_save_title)
            ScanDialog.DELETE -> stringResource(R.string.scanner_drop_title, index + 1)
            ScanDialog.DISCARD -> stringResource(R.string.scanner_discard_title)
        }) },
        text = if (active == ScanDialog.SAVE) {{
            OutlinedTextField(value = name, onValueChange = { input ->
                name = input.filterNot { it.isISOControl() || it == '/' || it == '\\' }.take(160)
            }, singleLine = true, label = { Text(stringResource(R.string.document_name)) },
                suffix = { if (!name.trim().endsWith(".pdf", ignoreCase = true)) Text(".pdf") })
        }} else null,
        confirmButton = {
            Button(enabled = !saving && (active != ScanDialog.SAVE || cleanName.isNotBlank()), onClick = {
                dialog = null
                when (active) {
                    ScanDialog.SAVE -> onSave("$cleanName.pdf", frames.acquireBatch())
                    ScanDialog.DISCARD -> onClose()
                    ScanDialog.DELETE -> {
                        frames.removeAt(index).release()
                        index = index.coerceAtMost(frames.lastIndex).coerceAtLeast(0)
                        stage = if (frames.isEmpty()) ScanStage.CAPTURE else ScanStage.REVIEW
                    }
                }
            }) {
                Text(stringResource(when (active) {
                    ScanDialog.SAVE -> R.string.scanner_save
                    ScanDialog.DISCARD -> R.string.scanner_discard
                    ScanDialog.DELETE -> R.string.scanner_drop
                }))
            }
        },
        dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun PageMenu(index: Int, count: Int, onMove: (Int) -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { AppIcon(R.drawable.ic_more, R.string.more_options) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (count > 1) {
                DropdownMenuItem(text = { Text(stringResource(R.string.scanner_move_earlier)) },
                    enabled = index > 0, onClick = { expanded = false; onMove(-1) })
                DropdownMenuItem(text = { Text(stringResource(R.string.scanner_move_later)) },
                    enabled = index < count - 1, onClick = { expanded = false; onMove(1) })
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.scanner_drop)) },
                leadingIcon = { AppIcon(R.drawable.ic_delete, null) }, onClick = { expanded = false; onDelete() })
        }
    }
}

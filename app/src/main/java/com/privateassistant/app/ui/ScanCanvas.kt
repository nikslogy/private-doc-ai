package com.privateassistant.app.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.privateassistant.app.R
import com.privateassistant.core.scanner.ScanPoint
import com.privateassistant.core.scanner.ScanQuad
import kotlin.math.roundToInt

/** Use precisely the same letterboxed rectangle for displaying the source and hit testing. */
private class FittedPage(container: IntSize, bitmap: Bitmap) {
    private val scale = minOf(container.width.toFloat() / bitmap.width, container.height.toFloat() / bitmap.height)
    val size = IntSize((bitmap.width * scale).roundToInt().coerceAtLeast(1),
        (bitmap.height * scale).roundToInt().coerceAtLeast(1))
    val offset = IntOffset((container.width - size.width) / 2, (container.height - size.height) / 2)

    fun position(point: ScanPoint) = Offset(offset.x + point.x.toFloat() * size.width,
        offset.y + point.y.toFloat() * size.height)
}

@Composable
internal fun ScanCanvas(bitmap: Bitmap, quad: ScanQuad?, onAdjust: (ScanQuad) -> Unit) {
    val current by rememberUpdatedState(quad)
    val description = stringResource(if (quad == null) R.string.preview_description else R.string.scanner_crop_hint)
    val interactive = if (quad == null) Modifier else Modifier.pointerInput(bitmap) {
        var activeCorner = -1
        var position = Offset.Zero
        detectDragGestures(
            onDragStart = { touch ->
                val fit = FittedPage(size, bitmap)
                val handles = current?.corners?.map(fit::position).orEmpty()
                val nearest = handles.indices.minByOrNull { (handles[it] - touch).getDistanceSquared() }
                activeCorner = nearest?.takeIf { (handles[it] - touch).getDistance() <= 38.dp.toPx() } ?: -1
                if (activeCorner >= 0) position = handles[activeCorner]
            },
            onDrag = { change, delta ->
                if (activeCorner >= 0) {
                    change.consume()
                    val fit = FittedPage(size, bitmap)
                    position += delta
                    current?.let { shape ->
                        val moved = shape.moved(activeCorner,
                            (position.x - fit.offset.x).toDouble() / fit.size.width,
                            (position.y - fit.offset.y).toDouble() / fit.size.height)
                        onAdjust(moved)
                    }
                }
            },
        )
    }
    Canvas(Modifier.fillMaxSize().padding(if (quad != null) 18.dp else 10.dp)
        .semantics { contentDescription = description }.then(interactive)) {
        val fit = FittedPage(IntSize(size.width.roundToInt(), size.height.roundToInt()), bitmap)
        drawImage(bitmap.asImageBitmap(), dstOffset = fit.offset, dstSize = fit.size)
        if (quad != null) {
            val corners = quad.corners.map(fit::position)
            val outline = Path().apply {
                corners.forEachIndexed { index, point ->
                    if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
                }
                close()
            }
            val mask = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(androidx.compose.ui.geometry.Rect(fit.offset.x.toFloat(), fit.offset.y.toFloat(),
                    (fit.offset.x + fit.size.width).toFloat(), (fit.offset.y + fit.size.height).toFloat()))
                addPath(outline)
            }
            val accent = Color(0xFF65FAD1)
            drawPath(mask, Color.Black.copy(alpha = 0.5f))
            drawPath(outline, Color.Black.copy(alpha = 0.55f), style = Stroke(4.dp.toPx()))
            drawPath(outline, accent, style = Stroke(2.dp.toPx()))
            for (handle in corners) {
                drawCircle(Color.Black.copy(alpha = 0.55f), 12.dp.toPx(), handle)
                drawCircle(Color.White, 10.dp.toPx(), handle)
                drawCircle(Color(0xFF126652), 7.dp.toPx(), handle)
                drawCircle(accent, 3.dp.toPx(), handle)
            }
        }
    }
}

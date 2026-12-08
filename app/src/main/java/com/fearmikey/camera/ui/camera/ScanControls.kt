package com.fearmikey.camera.ui.camera

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.data.engine.analysis.DocumentFrame
import com.fearmikey.camera.domain.model.DocumentQuad
import com.fearmikey.camera.domain.model.ScanFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * Scan mode UI. On the viewfinder: the document outline found live (mapped from the analysis
 * frame onto the preview like the Portrait face brackets), and a hint while none is in view.
 * After the shutter: a full-screen review with the flattened page, its looks and Save, plus a
 * corner editor (drag handles with a magnifier) when detection needs help.
 */

/** Live outline of the document in view. Must be laid out with the same bounds as [previewView]. */
@androidx.annotation.OptIn(TransformExperimental::class)
@Composable
fun DocumentOverlay(
    frameFlow: StateFlow<DocumentFrame>,
    previewView: PreviewView?,
    modifier: Modifier = Modifier,
    /** False while the top message pill is showing, which sits in the same place. */
    showHint: Boolean = true,
) {
    val frame by frameFlow.collectAsState()
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val cache = remember { TransformCache() }

    val points: List<Offset>? = remember(frame, previewView, viewSize) {
        val c = frame.corners ?: return@remember null
        val transform = cache.get(frame.transform, previewView, viewSize) ?: return@remember null
        val pts = FloatArray(8) { i -> c[i] * if (i % 2 == 0) frame.frameWidth else frame.frameHeight }
        transform.mapPoints(pts)
        List(4) { Offset(pts[2 * it], pts[2 * it + 1]) }
    }

    // "No document" only after a moment, so the hint doesn't flicker while moving.
    val hasDocument = points != null
    var noDocumentHint by remember { mutableStateOf(false) }
    LaunchedEffect(hasDocument) {
        noDocumentHint = false
        if (!hasDocument) {
            delay(1200)
            noDocumentHint = true
        }
    }

    val accent = CameraAccent
    Box(modifier.onSizeChanged { viewSize = it }) {
        if (points != null) {
            Canvas(Modifier.fillMaxSize()) {
                val path = Path().apply {
                    moveTo(points[0].x, points[0].y)
                    for (i in 1 until 4) lineTo(points[i].x, points[i].y)
                    close()
                }
                drawPath(path, accent.copy(alpha = 0.18f))
                drawPath(path, accent, style = Stroke(width = 3.dp.toPx(), join = StrokeJoin.Round))
                points.forEach { drawCircle(Color.White, radius = 5.dp.toPx(), center = it) }
            }
        }
        // At the top of the viewfinder (as Panorama's hint): the zoom row sits at the bottom.
        ScanHint(
            text = if (noDocumentHint && showHint) "Point at a document" else null,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp),
        )
    }
}

@Composable
private fun ScanHint(text: String?, modifier: Modifier = Modifier) {
    if (text == null) return
    Text(
        text,
        color = Color.White,
        style = MaterialTheme.typography.labelLarge,
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/**
 * The review after a Scan-mode shot. RESULT: the flattened page, its looks, Adjust and Save.
 * ADJUST: the photo with the outline's corners to drag. Back returns to the page from the
 * editor, otherwise discards the shot (nothing has been saved).
 */
@Composable
fun ScanReviewScreen(
    review: ScanReview,
    onCorners: (FloatArray) -> Unit,
    onResetCorners: () -> Unit,
    onFilter: (ScanFilter) -> Unit,
    onAdjust: () -> Unit,
    onDoneAdjusting: () -> Unit,
    onRetake: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val adjusting = review.step == ScanStep.ADJUST
    BackHandler {
        when {
            review.saving -> Unit
            adjusting && review.detectedCorners != null -> onDoneAdjusting()
            else -> onRetake()
        }
    }
    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black)
            // Take every touch so the camera UI underneath never reacts.
            .pointerInput(Unit) {
                awaitEachGesture {
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Text(
                if (adjusting) "Drag the corners to the page edges" else "Scan",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            )
            Box(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (adjusting) {
                    CornerEditor(review.source, review.corners, onCorners)
                } else {
                    PagePreview(review.preview)
                }
            }
            if (!adjusting) FilterRow(review.filter, enabled = !review.saving, onFilter = onFilter)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ReviewAction(Icons.Default.Close, "Retake", enabled = !review.saving, onClick = onRetake)
                if (adjusting) {
                    ReviewAction(Icons.Default.Refresh, "Reset", enabled = true, onClick = onResetCorners)
                    ReviewPrimary(Icons.Default.Check, "Done", busy = false, onClick = onDoneAdjusting)
                } else {
                    ReviewAction(Icons.Default.Crop, "Adjust", enabled = !review.saving, onClick = onAdjust)
                    ReviewPrimary(Icons.Default.Check, "Save", busy = review.saving, onClick = onSave)
                }
            }
        }
    }
}

@Composable
private fun PagePreview(preview: Bitmap?) {
    if (preview == null) {
        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(40.dp))
        return
    }
    val image = remember(preview) { preview.asImageBitmap() }
    Image(
        bitmap = image,
        contentDescription = "Scanned page",
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun FilterRow(selected: ScanFilter, enabled: Boolean, onFilter: (ScanFilter) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        ScanFilter.entries.forEach { filter ->
            val isSelected = filter == selected
            val bg by animateColorAsState(if (isSelected) CameraHighlight else Color.White.copy(alpha = 0.12f), tween(160), label = "scanFilterBg")
            Text(
                filter.label,
                color = if (isSelected) OnCameraHighlight else Color.White,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(bg)
                    .clickable(enabled = enabled && !isSelected) { onFilter(filter) }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
    }
}

@Composable
private fun ReviewAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) Color.White else Color.White.copy(alpha = 0.4f), modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun ReviewPrimary(icon: ImageVector, label: String, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(64.dp)
            .clip(CircleShape)
            .background(CameraAccent)
            .semantics { contentDescription = label }
            .clickable(enabled = !busy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(color = OnCameraAccent, strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
        } else {
            Icon(icon, contentDescription = null, tint = OnCameraAccent, modifier = Modifier.size(30.dp))
        }
    }
}

/**
 * The photo with the outline: the area outside it dimmed, a handle on each corner. Dragging a
 * handle (it doesn't have to be hit exactly) moves that corner; a magnifier shows what is under
 * the finger, since the finger hides the page edge. A move that would fold the outline over
 * itself is ignored.
 */
@Composable
private fun CornerEditor(source: Bitmap, corners: FloatArray, onCorners: (FloatArray) -> Unit) {
    // A screen-sized copy: drawing the full photo on every drag frame would be slow.
    val display by produceState<ImageBitmap?>(null, source) {
        value = withContext(Dispatchers.Default) {
            val scale = min(1f, EDITOR_MAX_SIDE / maxOf(source.width, source.height).toFloat())
            Bitmap.createScaledBitmap(
                source, (source.width * scale).roundToInt().coerceAtLeast(1), (source.height * scale).roundToInt().coerceAtLeast(1), true,
            ).asImageBitmap()
        }
    }
    val image = display ?: run {
        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(40.dp))
        return
    }
    val latest by rememberUpdatedState(corners)
    val accent = CameraAccent
    var dragging by remember { mutableIntStateOf(-1) }
    var finger by remember { mutableStateOf(Offset.Zero) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val scale = min(boxW / image.width, boxH / image.height)
        val dw = image.width * scale
        val dh = image.height * scale
        val left = (boxW - dw) / 2f
        val top = (boxH - dh) / 2f

        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(image, dw, dh) {
                    val touch = 48.dp.toPx()
                    detectDragGestures(
                        onDragStart = { pos ->
                            val c = latest
                            val (index, distance) = (0 until 4)
                                .map { i -> i to hypot(left + c[2 * i] * dw - pos.x, top + c[2 * i + 1] * dh - pos.y) }
                                .minBy { it.second }
                            dragging = if (distance <= touch) index else -1
                            finger = pos
                        },
                        onDragEnd = { dragging = -1 },
                        onDragCancel = { dragging = -1 },
                        onDrag = { change, amount ->
                            val i = dragging
                            if (i < 0) return@detectDragGestures
                            change.consume()
                            finger = change.position
                            val c = latest.copyOf()
                            c[2 * i] = (c[2 * i] + amount.x / dw).coerceIn(0f, 1f)
                            c[2 * i + 1] = (c[2 * i + 1] + amount.y / dh).coerceIn(0f, 1f)
                            if (DocumentQuad.isValid(c, image.width, image.height)) onCorners(c)
                        },
                    )
                },
        ) {
            drawImage(
                image,
                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
            )
            val pts = List(4) { Offset(left + corners[2 * it] * dw, top + corners[2 * it + 1] * dh) }
            val quad = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (k in 1 until 4) lineTo(pts[k].x, pts[k].y)
                close()
            }
            val outside = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(left, top, left + dw, top + dh))
                addPath(quad)
            }
            drawPath(outside, Color.Black.copy(alpha = 0.5f))
            drawPath(quad, accent, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
            val r = 13.dp.toPx()
            pts.forEachIndexed { k, p ->
                if (k == dragging) drawCircle(accent.copy(alpha = 0.25f), radius = r * 2.2f, center = p)
                drawCircle(Color.White, radius = r, center = p)
                drawCircle(accent, radius = r, center = p, style = Stroke(width = 3.dp.toPx()))
            }

            // Magnifier: 2.5x of the photo around the dragged corner, shown away from the finger.
            val i = dragging
            if (i >= 0) {
                val lr = 56.dp.toPx()
                val zoom = 2.5f
                val corner = pts[i]
                val center = Offset(
                    if (finger.x > size.width / 2) lr + 12.dp.toPx() else size.width - lr - 12.dp.toPx(),
                    lr + 12.dp.toPx(),
                )
                val lens = Path().apply { addOval(Rect(center, lr)) }
                clipPath(lens) {
                    drawRect(Color.Black, topLeft = center - Offset(lr, lr), size = androidx.compose.ui.geometry.Size(2 * lr, 2 * lr))
                    // The photo scaled by zoom, shifted so the corner lands in the lens center.
                    val zw = dw * zoom
                    val zh = dh * zoom
                    val ox = center.x - (corner.x - left) * zoom
                    val oy = center.y - (corner.y - top) * zoom
                    drawImage(
                        image,
                        dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()),
                        dstSize = IntSize(zw.roundToInt(), zh.roundToInt()),
                    )
                    val tick = 10.dp.toPx()
                    drawLine(accent, center - Offset(tick, 0f), center + Offset(tick, 0f), strokeWidth = 2.dp.toPx())
                    drawLine(accent, center - Offset(0f, tick), center + Offset(0f, tick), strokeWidth = 2.dp.toPx())
                }
                drawCircle(Color.White, radius = lr, center = center, style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
}

private const val EDITOR_MAX_SIDE = 2048f

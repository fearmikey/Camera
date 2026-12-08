package com.fearmikey.camera.ui.camera

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fearmikey.camera.domain.model.LensRow

/**
 * The zoom row on phones with rear lenses outside the default camera (issue #19): one pill per
 * extra lens ("0.6") and per preset of the default camera ("1", "2"), sorted by field of view,
 * styled like MainActivity's ZoomSwitcher. The highlight sits on the open lens, or on the
 * default camera's preset as in ZoomSwitcher, and shows the live zoom ("1.2x" on a zoomed ultra
 * wide). Tapping another camera's pill switches cameras (CameraViewModel.selectLensEntry).
 */
@Composable
fun LensZoomSwitcher(
    entries: List<LensRow.Entry>,
    /** CameraUiState.rearLensId: the open extra lens, null = the default camera. */
    activeLensId: String?,
    currentZoom: Float,
    onSelect: (LensRow.Entry) -> Unit,
    modifier: Modifier = Modifier,
    /** Preset being glided to on the open camera, null when idle or pinching. */
    targetZoom: Float? = null,
    /** Label angle in degrees (animateIconRotation), read in the draw phase. */
    labelRotation: () -> Float = { 0f },
) {
    val view = LocalView.current
    val pillSize = 42.dp
    val highlightIndex = LensRow.highlightedIndex(entries, activeLensId, currentZoom, targetZoom)
    val highlightX by animateDpAsState(
        pillSize * highlightIndex.coerceAtLeast(0),
        spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow),
        label = "lensZoomHighlight",
    )
    Surface(color = Color.Black.copy(alpha = 0.5f), shape = CircleShape, modifier = modifier) {
        Box(modifier = Modifier.padding(4.dp)) {
            if (highlightIndex >= 0) {
                Box(
                    Modifier
                        .offset { IntOffset(highlightX.roundToPx(), 0) }
                        .size(pillSize)
                        .background(CameraHighlight, CircleShape)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                entries.forEachIndexed { index, entry ->
                    val isSelected = index == highlightIndex
                    val labelColor by animateColorAsState(
                        if (isSelected) OnCameraHighlight else Color.White, tween(160), label = "lensZoomLabel"
                    )
                    val textScale by animateFloatAsState(
                        if (isSelected) 1f else 0.9f,
                        spring(stiffness = Spring.StiffnessMediumLow), label = "lensZoomTextScale"
                    )
                    Box(
                        modifier = Modifier
                            .size(pillSize)
                            .clip(CircleShape)
                            .clickable {
                                if (!isSelected || targetZoom != null) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                }
                                onSelect(entry)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        // Only the highlighted pill carries the "x" and the live value.
                        val label = formatZoom(if (isSelected) LensRow.liveLabel(entry, currentZoom) else entry.label)
                        Text(
                            text = if (isSelected) label else label.removeSuffix("x"),
                            color = labelColor,
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.graphicsLayer {
                                scaleX = textScale
                                scaleY = textScale
                                rotationZ = labelRotation()
                            },
                        )
                    }
                }
            }
        }
    }
}

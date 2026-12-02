package com.fearmikey.camera.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Taps on the viewfinder.
 *
 * Unlike detectTapGestures with a double-tap callback, [onTap] is called the moment the finger
 * lifts: tap-to-focus doesn't wait out the double-tap window (300 ms). A second tap right after
 * it, close to the first, goes to [onDoubleTap]; when that returns false (double-tap is switched
 * off) it counts as another tap. Holding one finger still calls [onLongPress] and swallows the
 * rest of that press. A press that turns into a pinch or a swipe (the parent's detector takes
 * the pointer) reports nothing.
 */
suspend fun PointerInputScope.detectViewfinderTaps(
    onTap: (Offset) -> Unit,
    onDoubleTap: () -> Boolean,
    onLongPress: (Offset) -> Unit,
) {
    var lastTapUptime = 0L
    var lastTapPosition: Offset? = null
    awaitEachGesture {
        val down = awaitFirstDown()
        val previous = lastTapPosition
        lastTapPosition = null
        val up = try {
            withTimeout(viewConfiguration.longPressTimeoutMillis) { waitForSingleUp() }
        } catch (_: PointerEventTimeoutCancellationException) {
            onLongPress(down.position)
            consumeUntilUp()
            null
        }
        if (up == null) return@awaitEachGesture
        up.consume()

        val isSecondTap = previous != null &&
            down.uptimeMillis - lastTapUptime <= viewConfiguration.doubleTapTimeoutMillis &&
            (up.position - previous).getDistance() <= DoubleTapReach.toPx()
        if (isSecondTap && onDoubleTap()) return@awaitEachGesture
        lastTapUptime = up.uptimeMillis
        lastTapPosition = up.position
        onTap(up.position)
    }
}

/** How far apart the two taps of a double-tap may land. */
private val DoubleTapReach = 100.dp

/**
 * The lifted finger of a one-finger press, or null once the press became something else: a
 * second finger, leaving the viewfinder, or another detector consuming the pointer.
 */
private suspend fun AwaitPointerEventScope.waitForSingleUp(): PointerInputChange? {
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.size != 1) return null
        val change = event.changes[0]
        if (change.changedToUp()) return change
        if (change.isConsumed || change.isOutOfBounds(size, extendedTouchPadding)) return null
        // The parent's pinch/mode-swipe detector sees each event after this one; it consumes
        // the pointer once it takes over, which is only visible in the final pass.
        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) return null
    }
}

/** Keeps the rest of a press away from other detectors (no pinch or swipe out of a long-press). */
private suspend fun AwaitPointerEventScope.consumeUntilUp() {
    do {
        val event = awaitPointerEvent()
        event.changes.forEach { it.consume() }
    } while (event.changes.any { it.pressed })
}

/**
 * Label of a long-press AE/AF lock, shown next to its focus ring. Tapping it releases the lock.
 * The touch area is taller than the pill.
 */
@Composable
fun FocusLockChip(onRelease: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .heightIn(min = 40.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Unlock focus and exposure",
                role = Role.Button,
                onClick = onRelease,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = CameraAccent, modifier = Modifier.size(14.dp))
            Text("AE/AF lock", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Preview(name = "AE/AF lock chip", widthDp = 160, heightDp = 60)
@Composable
private fun FocusLockChipPreview() {
    com.fearmikey.camera.ui.theme.ViewfinderTheme {
        Box(Modifier.background(Color(0xFF556B55)).padding(10.dp)) {
            FocusLockChip(onRelease = {})
        }
    }
}

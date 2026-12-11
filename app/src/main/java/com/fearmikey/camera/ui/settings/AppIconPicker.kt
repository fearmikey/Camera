package com.fearmikey.camera.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.AppIcon

/** Background and foreground layers of [icon]'s adaptive icon (tools/app-icons/generate.py). */
@DrawableRes
private fun AppIcon.background(): Int = when (this) {
    AppIcon.ORIGINAL -> R.drawable.ic_launcher_original_background
    AppIcon.NIGHT -> R.drawable.ic_launcher_night_background
    AppIcon.AMBER -> R.drawable.ic_launcher_amber_background
    AppIcon.PAPER -> R.drawable.ic_launcher_paper_background
    AppIcon.LENS_BARREL -> R.drawable.ic_launcher_lens_barrel_background
    AppIcon.GLASS_GLOW -> R.drawable.ic_launcher_glass_glow_background
    AppIcon.COATED -> R.drawable.ic_launcher_coated_background
    AppIcon.SOFT -> R.drawable.ic_launcher_soft_background
}

@DrawableRes
private fun AppIcon.foreground(): Int = when (this) {
    AppIcon.ORIGINAL -> R.drawable.ic_launcher_original_foreground
    AppIcon.NIGHT -> R.drawable.ic_launcher_night_foreground
    AppIcon.AMBER -> R.drawable.ic_launcher_amber_foreground
    AppIcon.PAPER -> R.drawable.ic_launcher_paper_foreground
    AppIcon.LENS_BARREL -> R.drawable.ic_launcher_lens_barrel_foreground
    AppIcon.GLASS_GLOW -> R.drawable.ic_launcher_glass_glow_foreground
    AppIcon.COATED -> R.drawable.ic_launcher_coated_foreground
    AppIcon.SOFT -> R.drawable.ic_launcher_soft_foreground
}

/**
 * [icon] as a launcher draws it with a circle mask: both 108-unit layers, of which a launcher
 * shows the central 72, so the layers are drawn at 1.5x [size] and the circle crops them.
 */
@Composable
fun AppIconImage(icon: AppIcon, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier = modifier.size(size).clip(CircleShape), contentAlignment = Alignment.Center) {
        Image(painterResource(icon.background()), contentDescription = null, modifier = Modifier.requiredSize(size * 1.5f))
        Image(painterResource(icon.foreground()), contentDescription = null, modifier = Modifier.requiredSize(size * 1.5f))
    }
}

/** Settings > App icon: the eight icons in a grid; a tap picks one (applied when the app is left). */
@Composable
fun AppIconDialog(current: AppIcon, onSelect: (AppIcon) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App icon") },
        text = {
            Column {
                Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppIcon.entries.chunked(4).forEach { row ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            row.forEach { icon -> AppIconChoice(icon, selected = icon == current, onClick = { onSelect(icon) }) }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    "The new icon appears when you leave the app. Some launchers remove the app's home-screen shortcut when the icon changes: add it again from the app list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun AppIconChoice(icon: AppIcon, selected: Boolean, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(60.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
    ) {
        AppIconImage(
            icon,
            size = 48.dp,
            modifier = Modifier.border(3.dp, ring, CircleShape).padding(5.dp),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            icon.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 2,
        )
    }
}

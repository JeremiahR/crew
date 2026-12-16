package com.hudack.crew.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.KeyboardTab
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hudack.crew.kit.Key
import com.hudack.crew.kit.Modifiers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Strip above the soft keyboard with keys the phone keyboard lacks:
 * esc, armable ctrl, tab, shift-tab, auto-repeating arrows, message/mic, and hide keyboard.
 */
@Composable
fun KeyStrip(
    controlArmed: Boolean,
    onToggleControl: () -> Unit,
    onKey: (Key, Modifiers) -> Unit,
    onMessage: () -> Unit,
    onHideKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        tonalElevation = 3.dp,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
        ) {
            WordKey(
                title = "esc",
                label = "Escape",
                armed = false,
                onPress = { onKey(Key.ESCAPE, Modifiers.NONE) },
            )
            WordKey(
                title = "ctrl",
                label = "Control",
                armed = controlArmed,
                onPress = onToggleControl,
            )
            IconKey(
                icon = Icons.AutoMirrored.Filled.KeyboardTab,
                label = "Tab",
                onPress = { onKey(Key.TAB, Modifiers.NONE) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.AutoMirrored.Filled.KeyboardTab,
                label = "Shift Tab",
                rotation = 180f,
                onPress = { onKey(Key.TAB, Modifiers.SHIFT) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                label = "Left",
                repeats = true,
                onPress = { onKey(Key.LEFT, Modifiers.NONE) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.Default.KeyboardArrowUp,
                label = "Up",
                repeats = true,
                onPress = { onKey(Key.UP, Modifiers.NONE) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.Default.KeyboardArrowDown,
                label = "Down",
                repeats = true,
                onPress = { onKey(Key.DOWN, Modifiers.NONE) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                label = "Right",
                repeats = true,
                onPress = { onKey(Key.RIGHT, Modifiers.NONE) },
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.Default.Mic,
                label = "Message or dictate",
                onPress = onMessage,
                modifier = Modifier.weight(1f),
            )
            IconKey(
                icon = Icons.Default.KeyboardHide,
                label = "Hide keyboard",
                onPress = onHideKeyboard,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun WordKey(
    title: String,
    label: String,
    armed: Boolean,
    onPress: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val bg = if (armed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface
    val fg = if (armed) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .semantics { contentDescription = label }
            .pointerInput(onPress) {
                detectTapGestures(onTap = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPress()
                })
            }
            .padding(horizontal = 9.dp),
    ) {
        Text(
            text = title,
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun IconKey(
    icon: ImageVector,
    label: String,
    repeats: Boolean = false,
    rotation: Float = 0f,
    onPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val bg = MaterialTheme.colorScheme.surface
    val fg = MaterialTheme.colorScheme.onSurface

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .semantics { contentDescription = label }
            .pointerInput(repeats, onPress) {
                if (repeats) {
                    detectTapGestures(
                        onPress = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPress()
                            val job = scope.launch {
                                delay(400)
                                while (true) {
                                    onPress()
                                    delay(70)
                                }
                            }
                            tryAwaitRelease()
                            job.cancel()
                        },
                    )
                } else {
                    detectTapGestures(onTap = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPress()
                    })
                }
            },
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier
                .size(18.dp)
                .rotate(rotation),
        )
    }
}

package com.hudack.crew

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.TermColor

/** Crew's accent: Cosmos Latte's blue. */
val CrewAccent = Color(0xFF1E66F5)
val CrewOrange = Color(0xFFDF8E1D)
val CrewGreen = Color(0xFF40A02B)
val CrewRed = Color(0xFFD20F39)

/**
 * The terminal's colors. Cosmos Latte in light mode, as Crew's screenshot has it;
 * Catppuccin Mocha, its dark sibling, in dark mode.
 */
data class TerminalTheme(
    val foreground: Int,
    val background: Int,
    val cursor: Int,
    /** ANSI 0–15. */
    val palette: IntArray,
    val isDark: Boolean,
) {
    fun colorInt(color: TermColor): Int = when (color) {
        TermColor.DefaultForeground -> foreground
        TermColor.DefaultBackground -> background
        is TermColor.Indexed -> if (color.index in 0..15) {
            palette[color.index]
        } else {
            val (r, g, b) = TermColor.xterm(color.index)
            argb(r, g, b)
        }
        is TermColor.Rgb -> argb(color.r, color.g, color.b)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is TerminalTheme && isDark == other.isDark && background == other.background)

    override fun hashCode(): Int = background

    companion object {
        private fun argb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        private fun hex(rgb: Int): Int = 0xFF000000.toInt() or rgb

        val Latte = TerminalTheme(
            foreground = hex(0x4C4F69),
            background = hex(0xEFF1F5),
            cursor = hex(0xDC8A78),
            palette = intArrayOf(
                0x5C5F77, 0xD20F39, 0x40A02B, 0xDF8E1D, 0x1E66F5, 0xEA76CB, 0x179299, 0xACB0BE,
                0x6C6F85, 0xD20F39, 0x40A02B, 0xDF8E1D, 0x1E66F5, 0xEA76CB, 0x179299, 0xBCC0CC,
            ).map(::hex).toIntArray(),
            isDark = false,
        )

        val Mocha = TerminalTheme(
            foreground = hex(0xCDD6F4),
            background = hex(0x1E1E2E),
            cursor = hex(0xF5E0DC),
            palette = intArrayOf(
                0x45475A, 0xF38BA8, 0xA6E3A1, 0xF9E2AF, 0x89B4FA, 0xF5C2E7, 0x94E2D5, 0xBAC2DE,
                0x585B70, 0xF38BA8, 0xA6E3A1, 0xF9E2AF, 0x89B4FA, 0xF5C2E7, 0x94E2D5, 0xA6ADC8,
            ).map(::hex).toIntArray(),
            isDark = true,
        )

        fun of(darkTheme: Boolean): TerminalTheme = if (darkTheme) Mocha else Latte
    }
}

private val CrewLightColors = lightColorScheme(
    primary = CrewAccent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF0A2463),
    secondary = Color(0xFF5C5F77),
    background = Color(0xFFEFF1F5),
    onBackground = Color(0xFF4C4F69),
    surface = Color(0xFFF6F7FA),
    onSurface = Color(0xFF4C4F69),
    surfaceVariant = Color(0xFFE6E9EF),
    onSurfaceVariant = Color(0xFF6C6F85),
    error = CrewRed,
)

private val CrewDarkColors = darkColorScheme(
    primary = Color(0xFF89B4FA),
    onPrimary = Color(0xFF11111B),
    primaryContainer = Color(0xFF1E3A6E),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFA6ADC8),
    background = Color(0xFF181825),
    onBackground = Color(0xFFCDD6F4),
    surface = Color(0xFF1E1E2E),
    onSurface = Color(0xFFCDD6F4),
    surfaceVariant = Color(0xFF313244),
    onSurfaceVariant = Color(0xFFA6ADC8),
    error = Color(0xFFF38BA8),
)

@Composable
fun CrewTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) CrewDarkColors else CrewLightColors,
        content = content,
    )
}

/** The status dot, matching the desktop and iPhone apps. */
@Composable
fun StatusDot(status: Agent.Status, modifier: Modifier = Modifier) {
    val label = when (status) {
        Agent.Status.NOT_STARTED -> "Not started"
        Agent.Status.RUNNING -> "Running"
        Agent.Status.BUSY -> "Working"
        Agent.Status.ATTENTION -> "Waiting for you"
        Agent.Status.STOPPED -> "Stopped"
        Agent.Status.FAILED -> "Stopped with a problem"
    }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val error = MaterialTheme.colorScheme.error

    val pulseAlpha = if (status == Agent.Status.BUSY) {
        val transition = rememberInfiniteTransition(label = "busy-dot")
        val alpha by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
            label = "busy-alpha",
        )
        alpha
    } else {
        1f
    }

    Canvas(
        modifier = modifier
            .size(10.dp)
            .semantics { contentDescription = label }
    ) {
        when (status) {
            Agent.Status.NOT_STARTED, Agent.Status.STOPPED -> {
                drawCircle(color = secondary, style = Stroke(width = 1.5.dp.toPx()))
            }
            Agent.Status.RUNNING -> drawCircle(color = CrewGreen)
            Agent.Status.BUSY -> drawCircle(color = accent.copy(alpha = pulseAlpha))
            Agent.Status.ATTENTION -> drawCircle(color = accent)
            Agent.Status.FAILED -> drawCircle(color = error)
        }
    }
}

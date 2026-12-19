package com.ultrondroid.assistant.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ultrondroid.assistant.data.OrbState
import com.ultrondroid.assistant.ui.theme.UltronColors

@Composable
fun UltronRedOrb(
    state: OrbState,
    size: Dp = 180.dp,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "ultron_orb_transition")

    val targetSpeedMultiplier = when (state) {
        OrbState.IDLE -> 1.0f
        OrbState.LISTENING -> 2.6f
        OrbState.THINKING -> 4.2f
        OrbState.SPEAKING -> 3.0f
    }

    val speedMultiplier by animateFloatAsState(
        targetValue = targetSpeedMultiplier,
        animationSpec = tween(durationMillis = 350),
        label = "orb_speed"
    )

    val baseAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 9000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "base_rotation"
    )

    val pulseDuration = when (state) {
        OrbState.IDLE -> 2200
        OrbState.LISTENING -> 850
        OrbState.THINKING -> 620
        OrbState.SPEAKING -> 460
    }

    val pulseFraction by transition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = pulseDuration, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "core_pulse"
    )

    val outerRotation = (baseAngle * speedMultiplier) % 360f
    val innerRotation = (-(baseAngle * speedMultiplier * 1.45f)) % 360f

    val glowAlpha = when (state) {
        OrbState.IDLE -> 0.45f
        OrbState.LISTENING -> 0.82f
        OrbState.THINKING -> 0.72f
        OrbState.SPEAKING -> 0.90f
    }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(size)) {
            val canvasRadius = this.size.minDimension / 2f
            val center = Offset(this.size.width / 2f, this.size.height / 2f)

            // 1. Radial Crimson Glow
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        UltronColors.GlowRed.copy(alpha = glowAlpha),
                        UltronColors.DarkCrimson.copy(alpha = glowAlpha * 0.45f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = canvasRadius
                ),
                radius = canvasRadius,
                center = center
            )

            // 2. Subtle HUD Calibration Circle
            drawCircle(
                color = UltronColors.DarkCrimson.copy(alpha = 0.85f),
                radius = canvasRadius * 0.86f,
                center = center,
                style = Stroke(width = canvasRadius * 0.015f)
            )

            // 3. Outer Counter-Clockwise / Clockwise HUD Ring (3 Arc Segments)
            val outerRingRadius = canvasRadius * 0.80f
            val outerStroke = canvasRadius * 0.045f
            rotate(degrees = outerRotation, pivot = center) {
                val arcTopLeft = Offset(center.x - outerRingRadius, center.y - outerRingRadius)
                val arcSize = Size(outerRingRadius * 2f, outerRingRadius * 2f)
                val segmentAngles = listOf(0f, 120f, 240f)
                segmentAngles.forEach { startAngle ->
                    drawArc(
                        color = UltronColors.CoreRed,
                        startAngle = startAngle + 10f,
                        sweepAngle = 82f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = outerStroke, cap = StrokeCap.Round)
                    )
                }
            }

            // 4. Inner Counter-Rotating HUD Ring (4 Micro Segments)
            val innerRingRadius = canvasRadius * 0.62f
            val innerStroke = canvasRadius * 0.032f
            rotate(degrees = innerRotation, pivot = center) {
                val arcTopLeft = Offset(center.x - innerRingRadius, center.y - innerRingRadius)
                val arcSize = Size(innerRingRadius * 2f, innerRingRadius * 2f)
                val segmentAngles = listOf(15f, 105f, 195f, 285f)
                segmentAngles.forEach { startAngle ->
                    drawArc(
                        color = UltronColors.BrightRed,
                        startAngle = startAngle,
                        sweepAngle = 52f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = innerStroke, cap = StrokeCap.Round)
                    )
                }
            }

            // 5. Pulsing Energy Core
            val coreRadius = (canvasRadius * 0.34f) * pulseFraction
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (state == OrbState.IDLE) 0.55f else 0.90f),
                        UltronColors.BrightRed,
                        UltronColors.CoreRed,
                        UltronColors.DarkCrimson
                    ),
                    center = center,
                    radius = coreRadius
                ),
                radius = coreRadius,
                center = center
            )

            // 6. Core Outer Rim Highlight
            drawCircle(
                color = UltronColors.BrightRed.copy(alpha = 0.75f),
                radius = coreRadius * 1.12f,
                center = center,
                style = Stroke(width = canvasRadius * 0.014f)
            )
        }
    }
}

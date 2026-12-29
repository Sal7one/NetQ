package com.sal7one.testingnetworkstuff

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sal7one.netq.observer.NetworkQuality
import kotlin.math.*

// Give each default classification interval a quarter of the dial.
internal fun dialPosition(kbps: Double): Float = when {
    kbps < 150 -> (kbps.coerceAtLeast(0.0) / 150)
    kbps < 550 -> (1 + (kbps - 150) / 400)
    kbps < 2000 -> (2 + (kbps - 550) / 1450)
    else -> (4 - 2000 / kbps)
}.toFloat() / 4

internal val NetworkQuality.tint: Color get() = when (this) {
    NetworkQuality.POOR -> Color(0xFFFF8C79)
    NetworkQuality.MODERATE -> Amber
    NetworkQuality.GOOD -> Ice
    NetworkQuality.EXCELLENT -> Mint
    NetworkQuality.UNKNOWN -> Soft
}

@Composable
internal fun Dial(kbps: Double?, label: String, title: String, tint: Color) {
    val active = if (kbps == null) Soft else if (tint == Soft) Mint else tint
    val progress by animateFloatAsState(dialPosition(kbps ?: 0.0), tween(430))
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.widthIn(max = 334.dp).fillMaxWidth().aspectRatio(1.36f)) {
            val origin = Offset(center.x, size.height * 0.65f)
            val radius = size.width * 0.455f
            fun point(t: Float, distance: Float): Offset {
                val a = (150.0 + 240.0 * t) * PI / 180
                return origin + Offset(cos(a).toFloat(), sin(a).toFloat()) * radius * distance
            }
            drawCircle(Brush.radialGradient(listOf(active.copy(0.11f), Color.Transparent), origin, radius),
                radius, origin)
            val end = point(progress, 0.94f)
            if (kbps != null) {
                drawCircle(Brush.radialGradient(listOf(active.copy(0.33f), Color.Transparent), end, radius * 0.32f),
                    radius * 0.32f, end)
            }
            for (i in 0..96) {
                val t = i / 96f
                val lit = kbps != null && t <= progress
                val color = if (lit) lerp(Color(0xFF3B8CA2), active, t / max(progress, 0.01f)) else Line
                drawLine(color, point(t, if (i % 24 == 0) 0.80f else 0.875f), point(t, 1f),
                    radius * 0.021f, StrokeCap.Round)
            }
            for (i in 0..4) {
                drawCircle(Soft, 1.6.dp.toPx(), point(i / 4f, 1.075f))
            }
            if (kbps != null) {
                drawLine(Paper, point(progress, 0.835f), point(progress, 1.04f), radius * 0.027f, StrokeCap.Round)
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(top = 52.dp)
                .semantics(mergeDescendants = true) {}) {
            Caption(title)
            Text(rateValue(kbps), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
                fontSize = 62.sp, lineHeight = 68.sp, letterSpacing = (-2.5).sp)
            Text(rateUnit(kbps), color = Soft, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.background(active.copy(0.12f), CircleShape).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(7.dp).background(active, CircleShape))
                Text(label, color = active, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun RateChart(values: List<Double>, title: String, empty: String, color: Color = Mint,
    comparison: List<Double> = emptyList(), secondLabel: String = "") {
    val peak = max(values.maxOrNull() ?: 0.0, comparison.maxOrNull() ?: 0.0)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (values.isNotEmpty()) Note("Peak  ${rate(peak)}")
    }
    if (values.isEmpty()) {
        Note(empty)
        return
    }
    Canvas(Modifier.fillMaxWidth().height(84.dp).padding(vertical = 5.dp, horizontal = 5.dp)
        .semantics { contentDescription = "${values.size} readings, first ${rate(values.first())}, latest ${rate(values.last())}" }) {
        for (i in 0..3) {
            val y = size.height * i / 3
            drawLine(Line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
        }
        fun series(data: List<Double>, tint: Color, filled: Boolean) {
            val line = Path()
            var last = Offset.Zero
            data.forEachIndexed { i, rate ->
                val x = if (data.size == 1) size.width else i * size.width / data.lastIndex
                last = Offset(x, size.height * (1 - rate / max(1.0, peak)).toFloat())
                if (i == 0) line.moveTo(x, last.y) else line.lineTo(x, last.y)
            }
            drawPath(line, tint, style = Stroke((if (filled) 2.5f else 1.5f).dp.toPx(),
                cap = StrokeCap.Round, join = StrokeJoin.Round))
            if (filled && data.size > 1) {
                line.lineTo(size.width, size.height)
                line.lineTo(0f, size.height)
                line.close()
                drawPath(line, Brush.verticalGradient(listOf(tint.copy(0.25f), Color.Transparent)))
            }
            drawCircle(tint.copy(0.18f), 8.dp.toPx(), last)
            drawCircle(tint, 4.dp.toPx(), last)
        }
        if (comparison.isNotEmpty()) series(comparison, Ice, false)
        series(values, color, true)
    }
    if (comparison.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Note("Estimate  ${rate(values.last())}", color)
            Note("$secondLabel  ${rate(comparison.last())}", Ice)
        }
    }
}

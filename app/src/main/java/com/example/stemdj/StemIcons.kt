package com.example.stemdj

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * Small line icons for the stems, drawn on a 24 × 24 grid (Material has no
 * drum, bass or guitar icon): drums, bass (bass clef), other (notes),
 * vocals (mic), guitar, piano — the order of STEM_LABELS.
 */
@Composable
fun StemIcon(stem: Int, color: Color, modifier: Modifier) {
    Canvas(modifier.semantics { contentDescription = STEM_LABELS.getOrElse(stem) { "" } }) {
        val u = size.minDimension / 24f
        if (u <= 0f) return@Canvas
        translate((size.width - 24f * u) / 2f, (size.height - 24f * u) / 2f) {
            val ctx = Icon24(this, u, color)
            when (stem) {
                0 -> ctx.drums()
                1 -> ctx.bassClef()
                2 -> ctx.notes()
                3 -> ctx.mic()
                4 -> ctx.guitar()
                5 -> ctx.piano()
            }
        }
    }
}

private class Icon24(val d: DrawScope, val u: Float, val c: Color) {
    private val w = 1.8f
    private fun p(x: Float, y: Float) = Offset(x * u, y * u)
    private fun stroke(width: Float = w) = Stroke(width * u, cap = StrokeCap.Round)
    private fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float = w) =
        d.drawLine(c, p(x1, y1), p(x2, y2), width * u, StrokeCap.Round)
    private fun oval(l: Float, t: Float, r: Float, b: Float, fill: Boolean = false) =
        d.drawOval(c, p(l, t), Size((r - l) * u, (b - t) * u), style = if (fill) androidx.compose.ui.graphics.drawscope.Fill else stroke())
    private fun circle(x: Float, y: Float, r: Float, fill: Boolean = false) =
        d.drawCircle(c, r * u, p(x, y), style = if (fill) androidx.compose.ui.graphics.drawscope.Fill else stroke())
    private fun path(build: Path.() -> Unit, fill: Boolean = false) {
        val path = Path().apply(build)
        d.drawPath(path, c, style = if (fill) androidx.compose.ui.graphics.drawscope.Fill else stroke())
    }
    private fun Path.m(x: Float, y: Float) = moveTo(x * u, y * u)
    private fun Path.l(x: Float, y: Float) = lineTo(x * u, y * u)
    private fun Path.cu(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
        cubicTo(x1 * u, y1 * u, x2 * u, y2 * u, x3 * u, y3 * u)

    /** Snare drum with two crossed sticks. */
    fun drums() {
        oval(4f, 10f, 20f, 14f)
        line(4f, 12f, 4f, 18f)
        line(20f, 12f, 20f, 18f)
        path({ m(4f, 18f); cu(4f, 21f, 20f, 21f, 20f, 18f) })
        line(7f, 9f, 14f, 2.5f)
        line(17f, 9f, 10f, 2.5f)
    }

    /** Bass clef: low register. */
    fun bassClef() {
        circle(6.5f, 8.5f, 1.8f, fill = true)
        path({ m(5f, 8.5f); cu(5f, 3.5f, 16f, 2.5f, 16f, 9f); cu(16f, 14.5f, 11f, 18.5f, 5f, 21f) }, )
        circle(19.5f, 6.5f, 1.3f, fill = true)
        circle(19.5f, 11.5f, 1.3f, fill = true)
    }

    /** Two beamed eighth notes: "the rest" (synths, strings…). */
    fun notes() {
        oval(4f, 15.5f, 9.5f, 19.5f, fill = true)
        oval(14f, 13.5f, 19.5f, 17.5f, fill = true)
        line(9.2f, 17.5f, 9.2f, 5f)
        line(19.2f, 15.5f, 19.2f, 3f)
        line(9.2f, 5f, 19.2f, 3f, width = 2.6f)
    }

    /** Microphone. */
    fun mic() {
        d.drawRoundRect(c, p(9f, 2f), Size(6f * u, 11f * u), androidx.compose.ui.geometry.CornerRadius(3f * u, 3f * u), style = stroke())
        path({ m(6f, 10f); cu(6f, 18f, 18f, 18f, 18f, 10f) })
        line(12f, 16f, 12f, 20.5f)
        line(8.5f, 20.5f, 15.5f, 20.5f)
    }

    /** Acoustic guitar: body, sound hole, neck. */
    fun guitar() {
        circle(9.5f, 16f, 5f)
        circle(13f, 11f, 3.4f)
        circle(10.6f, 14.6f, 1.3f, fill = true)
        line(15.2f, 8.8f, 20.5f, 3.5f, width = 2.2f)
        line(19.5f, 2.5f, 21.5f, 4.5f, width = 2.4f)
    }

    /** Keyboard: white keys with three black keys. */
    fun piano() {
        d.drawRoundRect(c, p(3f, 5f), Size(18f * u, 14f * u), androidx.compose.ui.geometry.CornerRadius(1.5f * u, 1.5f * u), style = stroke())
        for (x in listOf(7.5f, 12f, 16.5f)) {
            line(x, 13f, x, 19f, width = 1.4f)
            d.drawRect(c, p(x - 1.3f, 5f), Size(2.6f * u, 8f * u))
        }
    }
}

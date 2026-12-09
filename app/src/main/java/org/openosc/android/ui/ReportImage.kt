package org.openosc.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface

/** Adds a dark footer with text lines under a picture (the scope plot), for self-documenting shares. */
object ReportImage {
    fun withFooter(picture: Bitmap, lines: List<String>): Bitmap {
        if (lines.isEmpty()) return picture
        // Layers render to hardware bitmaps, which a software canvas cannot draw.
        val src = if (android.os.Build.VERSION.SDK_INT >= 26 && picture.config == Bitmap.Config.HARDWARE) {
            picture.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            picture
        }
        val text = (src.width / 48f).coerceIn(18f, 40f)
        val lineH = text * 1.35f
        val pad = text * 0.8f
        val footer = (pad * 2 + lineH * lines.size).toInt()
        val out = Bitmap.createBitmap(src.width, src.height + footer, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(0xFF0B0F14.toInt())
        c.drawBitmap(src, 0f, 0f, null)
        val rule = Paint().apply { color = 0xFF3A4A5C.toInt(); strokeWidth = 2f }
        c.drawLine(0f, src.height.toFloat(), src.width.toFloat(), src.height.toFloat(), rule)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = text
            typeface = Typeface.MONOSPACE
        }
        lines.forEachIndexed { i, line ->
            paint.color = when {
                i == 0 -> 0xFF64B5F6.toInt()
                line.startsWith("CH1") -> 0xFFFFD54F.toInt()
                line.startsWith("CH2") -> 0xFF4DD0E1.toInt()
                else -> 0xFFE6EDF3.toInt()
            }
            c.drawText(line, pad, src.height + pad + lineH * (i + 0.8f), paint)
        }
        return out
    }
}

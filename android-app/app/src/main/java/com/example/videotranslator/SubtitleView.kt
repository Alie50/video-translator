package com.example.videotranslator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * يرسم الترجمة داخل الصورة (أسفل الوسط) بخط عربي، من اليمين لليسار،
 * نص أبيض بحد أسود رفيع — بدون أشرطة إضافية.
 */
class SubtitleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var typeface: Typeface? = null
    var current: String = ""

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f * resources.displayMetrics.density
        color = Color.WHITE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (current.isBlank()) return
        paint.typeface = typeface
        val maxWidth = max(width - 48, 100)
        val layout = StaticLayout.Builder
            .obtain(current, 0, current.length, paint, maxWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setLineSpacing(2f, 1f)
            .build()

        val x = (width - layout.width) / 2f
        val y = height - layout.height - 24f * resources.displayMetrics.density

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.BLACK
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }
}

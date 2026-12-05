package com.formendurance.headunit.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * Exact 3-bar Form Endurance mark from form-mobile/App.tsx:
 *   viewBox 0 0 100 100:
 *     Rect(15, 14, 70, 16)
 *     Rect(15, 42, 52, 16)
 *     Rect(15, 70, 30, 16)
 */
class FormMarkView(context: Context, color: Int = FormTheme.INK) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = minOf(width, height).toFloat() / 100f
        if (s <= 0f) return
        canvas.drawRect(15f * s, 14f * s, 85f * s, 30f * s, paint)
        canvas.drawRect(15f * s, 42f * s, 67f * s, 58f * s, paint)
        canvas.drawRect(15f * s, 70f * s, 45f * s, 86f * s, paint)
    }
}

package com.qin.rubscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.max

/**
 * Диагностический оверлей поверх превью (только при включённом логировании):
 * зелёный контур найденной купюры (FULL/PARTIAL), оранжевые стороны для ONE_CORNER
 * и компактная подпись со статусом формы и уверенностью.
 */
class ShapeOverlayView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private val green = Color.rgb(34, 197, 94)
    private val greenFill = Color.argb(46, 34, 197, 94)
    private val orange = Color.rgb(245, 158, 11)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = greenFill
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(7f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(150, 0, 0, 0)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = green
    }
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        color = green
    }
    private val captionBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(180, 16, 20, 24)
    }
    private val captionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val path = Path()
    private val dotPoints = ArrayList<PointF>(4)
    private val captionRect = RectF()

    private var shape: ShapeResult? = null
    private var caption: String = ""

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    fun update(result: ShapeResult, text: String) {
        shape = result
        caption = text
        invalidate()
    }

    fun clear() {
        shape = null
        caption = ""
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val result = shape
        if (result != null && result.frameW > 0 && result.frameH > 0) {
            drawShape(canvas, result)
        }
        if (caption.isNotEmpty()) drawCaption(canvas)
    }

    private fun drawShape(canvas: Canvas, result: ShapeResult) {
        val corners = result.corners
        if (corners.size < 3) return

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        // PreviewView по умолчанию FILL_CENTER: масштабируем кадр с центрированием.
        val scale = max(vw / result.frameW, vh / result.frameH)
        val dx = (vw - result.frameW * scale) * 0.5f
        val dy = (vh - result.frameH * scale) * 0.5f

        dotPoints.clear()
        for (p in corners) {
            dotPoints.add(PointF(p.x * scale + dx, p.y * scale + dy))
        }

        when (result.status) {
            ShapeStatus.FULL, ShapeStatus.PARTIAL -> {
                val color = green
                fillPaint.color = greenFill
                strokePaint.color = color
                dotStrokePaint.color = color

                path.reset()
                path.moveTo(dotPoints[0].x, dotPoints[0].y)
                for (i in 1 until dotPoints.size) path.lineTo(dotPoints[i].x, dotPoints[i].y)
                path.close()

                canvas.drawPath(path, fillPaint)
                canvas.drawPath(path, shadowPaint)
                canvas.drawPath(path, strokePaint)
                for (pt in dotPoints) {
                    canvas.drawCircle(pt.x, pt.y, dp(6f), dotFillPaint)
                    canvas.drawCircle(pt.x, pt.y, dp(6f), dotStrokePaint)
                }
            }
            ShapeStatus.ONE_CORNER -> {
                // corners = [угол, конец первой стороны, конец второй стороны]
                if (dotPoints.size >= 3) {
                    val corner = dotPoints[0]
                    strokePaint.color = orange
                    dotStrokePaint.color = orange
                    for (i in 1..2) {
                        canvas.drawLine(corner.x, corner.y, dotPoints[i].x, dotPoints[i].y, shadowPaint)
                        canvas.drawLine(corner.x, corner.y, dotPoints[i].x, dotPoints[i].y, strokePaint)
                        canvas.drawCircle(dotPoints[i].x, dotPoints[i].y, dp(5f), dotFillPaint)
                        canvas.drawCircle(dotPoints[i].x, dotPoints[i].y, dp(5f), dotStrokePaint)
                    }
                    canvas.drawCircle(corner.x, corner.y, dp(6.5f), dotFillPaint)
                    canvas.drawCircle(corner.x, corner.y, dp(6.5f), dotStrokePaint)
                }
            }
            else -> {}
        }
    }

    private fun drawCaption(canvas: Canvas) {
        val fm = captionTextPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val pad = dp(8f)
        val left = dp(12f)
        val top = dp(12f)
        val textWidth = captionTextPaint.measureText(caption)
        captionRect.set(left, top, left + textWidth + pad * 2f, top + textHeight + pad * 2f)
        canvas.drawRoundRect(captionRect, dp(8f), dp(8f), captionBgPaint)
        canvas.drawText(caption, left + pad, top + pad - fm.ascent, captionTextPaint)
    }

    private fun dp(value: Float): Float = value * density
}

package com.nuaimat.cactus_mirage_live

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** Draws detection boxes, labels, masks and OCR boxes over the camera preview. */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Obj(val id: Int, val name: String, val score: Double, val box: FloatArray, val masks: List<FloatArray>)
    data class Txt(val string: String, val box: FloatArray)

    private var result: MirageJson.MirageResult? = null
    private var imgW = 480f
    private var imgH = 640f
    private var drawMasks = true
    private var drawOcr = true

    private val density = resources.displayMetrics.density
    private val palette = intArrayOf(
        Color.parseColor("#FF2E63"), Color.parseColor("#FFB300"), Color.parseColor("#43A047"),
        Color.parseColor("#1E88E5"), Color.parseColor("#8E24AA"), Color.parseColor("#F6A800"),
        Color.parseColor("#00ACC1"), Color.parseColor("#C0CA33"), Color.parseColor("#D81B60"),
        Color.parseColor("#3949AB"), Color.parseColor("#FB8C00"), Color.parseColor("#7CB342")
    )

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val maskStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }
    private val ocrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00E5FF")
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(9f, 6f), 0f)
    }
    private val ocrTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        textSize = 11f * density
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }
    private val path = Path()

    fun setResult(
        res: MirageJson.MirageResult,
        uprightW: Int, uprightH: Int,
        showMasks: Boolean, showOcr: Boolean
    ) {
        result = res
        imgW = uprightW.toFloat()
        imgH = uprightH.toFloat()
        drawMasks = showMasks
        drawOcr = showOcr
        invalidate()
    }

    fun clearResult() {
        result = MirageJson.empty()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val res = result ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        // fit-center mapping of the model image into the view, matching PreviewView FitCenter
        val scale = min(vw / imgW, vh / imgH)
        val offX = (vw - imgW * scale) / 2f
        val offY = (vh - imgH * scale) / 2f
        val px = FloatArray(4)

        fun mx(n: Float) = offX + n / 1000f * imgW * scale
        fun my(n: Float) = offY + n / 1000f * imgH * scale

        val objects = res.objects
        // masks first, then boxes, then labels so boxes stay readable
        if (drawMasks) {
            for (i in objects.indices) {
                val obj = objects[i]
                val c = palette[obj.id.coerceAtLeast(0) % palette.size] and 0x00FFFFFF
                for (poly in obj.masks) {
                    if (poly.size < 6) continue
                    path.reset()
                    path.moveTo(mx(poly[0]), my(poly[1]))
                    var k = 2
                    while (k + 1 < poly.size) {
                        path.lineTo(mx(poly[k]), my(poly[k + 1]))
                        k += 2
                    }
                    path.close()
                    maskPaint.color = c or (72 shl 24)
                    canvas.drawPath(path, maskPaint)
                    maskStrokePaint.color = c or (180 shl 24)
                    canvas.drawPath(path, maskStrokePaint)
                }
            }
        }

        for (i in objects.indices) {
            val obj = objects[i]
            val color = palette[obj.id.coerceAtLeast(0) % palette.size]
            boxPaint.color = color
            px[0] = mx(obj.box[0]); px[1] = my(obj.box[1])
            px[2] = mx(obj.box[2]); px[3] = my(obj.box[3])
            val rect = RectF(min(px[0], px[2]), min(px[1], px[3]), max(px[0], px[2]), max(px[1], px[3]))
            canvas.drawRect(rect, boxPaint)

            val label = "${obj.name} ${"%.2f".format(obj.score)}"
            val tw = textPaint.measureText(label)
            val th = textPaint.textSize + 4f * density
            var chipTop = rect.top - th
            if (chipTop < offY) chipTop = rect.top + 2f
            var chipLeft = rect.left
            if (chipLeft + tw + 8f * density > vw) chipLeft = vw - tw - 8f * density
            chipPaint.color = color
            canvas.drawRoundRect(
                chipLeft, chipTop, chipLeft + tw + 8f * density, chipTop + th, 6f, 6f, chipPaint
            )
            canvas.drawText(label, chipLeft + 4f * density, chipTop + th - 5f * density, textPaint)
        }

        if (drawOcr) {
            for (t in res.texts) {
                if (t.string.isEmpty()) continue
                px[0] = mx(t.box[0]); px[1] = my(t.box[1])
                px[2] = mx(t.box[2]); px[3] = my(t.box[3])
                val rect = RectF(min(px[0], px[2]), min(px[1], px[3]), max(px[0], px[2]), max(px[1], px[3]))
                canvas.drawRect(rect, ocrPaint)
                canvas.drawText(t.string, rect.left + 2f, rect.bottom + 12f * density, ocrTextPaint)
            }
        }
    }
}

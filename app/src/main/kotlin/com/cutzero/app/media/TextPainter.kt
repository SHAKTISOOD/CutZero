package com.cutzero.app.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.media3.effect.BitmapOverlay
import com.cutzero.app.model.TextClip
import com.cutzero.app.model.TextFont
import com.cutzero.app.model.visibleAt
import kotlin.math.ceil
import kotlin.math.min

/**
 * Draws text overlays. The preview and the export both use this. Text is always laid out for a
 * 1080-pixel short side and then scaled, so lines break in the same places at every size.
 */
object TextPainter {
    private const val BASE = 1080f

    private val typefaces = TextFont.entries.associateWith {
        Typeface.create(it.family, if (it.bold) Typeface.BOLD else Typeface.NORMAL)
    }

    fun typeface(font: TextFont): Typeface = typefaces.getValue(font)

    private fun layout(clip: TextClip, frameWidth: Float): StaticLayout {
        val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
            color = clip.color
            textSize = clip.size * BASE
            typeface = typeface(clip.font)
            // Keeps light text readable on bright footage.
            setShadowLayer(textSize * 0.07f, 0f, textSize * 0.03f, 0x99000000.toInt())
        }
        return StaticLayout.Builder
            .obtain(clip.text, 0, clip.text.length, paint, ceil(frameWidth * 0.94f).toInt())
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .build()
    }

    fun draw(canvas: Canvas, clip: TextClip, width: Float, height: Float) {
        val scale = min(width, height) / BASE
        val layout = layout(clip, width / scale)
        canvas.save()
        canvas.translate(clip.x * width, clip.y * height)
        canvas.scale(scale, scale)
        canvas.translate(-layout.width / 2f, -layout.height / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    /** Where the text sits in a [width] by [height] frame. */
    fun bounds(clip: TextClip, width: Float, height: Float): RectF {
        val scale = min(width, height) / BASE
        val layout = layout(clip, width / scale)
        val w = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: 0f
        val halfW = w * scale / 2
        val halfH = layout.height * scale / 2
        val cx = clip.x * width
        val cy = clip.y * height
        return RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }
}

/** Puts the text for each moment on top of the exported video, redrawing only when it changes. */
class TextFrameOverlay(
    private val texts: List<TextClip>,
    private val width: Int,
    private val height: Int,
) : BitmapOverlay() {
    private var shown: List<TextClip>? = null
    private lateinit var bitmap: Bitmap

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val now = texts.visibleAt(presentationTimeUs / 1000)
        if (now != shown) {
            shown = now
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { image ->
                val canvas = Canvas(image)
                now.sortedByDescending { it.lane }.forEach { TextPainter.draw(canvas, it, width.toFloat(), height.toFloat()) }
            }
        }
        return bitmap
    }
}

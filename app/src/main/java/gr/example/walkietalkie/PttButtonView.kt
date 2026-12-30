package gr.example.walkietalkie

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/** Large touch target PTT. Pointer movement does not cancel transmission; only the
 * original pointer release (or a real ACTION_CANCEL) ends the press. */
class PttButtonView(context: Context) : View(context) {
    var onPressStart: (() -> Boolean)? = null
    var onPressEnd: (() -> Unit)? = null
    var onLockedTap: (() -> Unit)? = null
    var lockMode: Boolean = false
    var isTransmitting: Boolean = false
        set(value) { field = value; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var acceptedPress = false

    init {
        isClickable = true
        isFocusable = true
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        contentDescription = "Push to talk"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // The view includes an invisible touch margin around the visible button.
        // Draw inside that margin so the hit target can stay generous without
        // making the red circle visually oversized.
        val touchInset = 18f * resources.displayMetrics.density
        val side = (min(width, height).toFloat() - touchInset).coerceAtLeast(1f)
        val cx = width / 2f
        val cy = height / 2f
        val radius = side * 0.405f

        // Soft outer aura and double ring.
        paint.style = Paint.Style.FILL
        paint.color = if (isTransmitting) 0x55FF321C else 0x33FF4B32
        paint.setShadowLayer(side * 0.075f, 0f, 0f, if (isTransmitting) 0xFFFF321C.toInt() else 0xFFFF4935.toInt())
        canvas.drawCircle(cx, cy, radius * 1.12f, paint)
        paint.clearShadowLayer()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = side * 0.018f
        paint.color = if (isTransmitting) 0xFFFFB1A2.toInt() else 0xFFFF705D.toInt()
        canvas.drawCircle(cx, cy, radius * 1.09f, paint)
        paint.strokeWidth = side * 0.009f
        paint.color = 0x88FF7664.toInt()
        canvas.drawCircle(cx, cy, radius * 1.15f, paint)

        // Main red gradient button.
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(cx, cy - radius, cx, cy + radius,
            if (isTransmitting) 0xFFFF4C32.toInt() else 0xFFF52E19.toInt(),
            if (isTransmitting) 0xFF9E130D.toInt() else 0xFF9F100B.toInt(), Shader.TileMode.CLAMP)
        paint.setShadowLayer(side * 0.045f, 0f, side * 0.025f, 0xAA000000.toInt())
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null
        paint.clearShadowLayer()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = side * 0.012f
        paint.color = 0xFFFF8B79.toInt()
        canvas.drawCircle(cx, cy, radius, paint)

        // Microphone glyph.
        val micTop = cy - radius * 0.48f
        val micBottom = cy - radius * 0.06f
        val micWidth = radius * 0.22f
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawRoundRect(cx - micWidth / 2, micTop, cx + micWidth / 2, micBottom,
            micWidth / 2, micWidth / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = side * 0.025f
        paint.strokeCap = Paint.Cap.ROUND
        val micPath = Path().apply {
            moveTo(cx - radius * 0.29f, cy - radius * 0.13f)
            cubicTo(cx - radius * 0.29f, cy + radius * 0.20f, cx + radius * 0.29f, cy + radius * 0.20f, cx + radius * 0.29f, cy - radius * 0.13f)
        }
        canvas.drawPath(micPath, paint)
        canvas.drawLine(cx, cy + radius * 0.20f, cx, cy + radius * 0.38f, paint)
        canvas.drawLine(cx - radius * 0.17f, cy + radius * 0.38f, cx + radius * 0.17f, cy + radius * 0.38f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = side * 0.19f
        canvas.drawText(if (isTransmitting) "ΜΙΛΑΣ" else "PTT", cx, cy + radius * 0.70f, paint)
        paint.typeface = Typeface.DEFAULT
        paint.textSize = side * 0.046f
        paint.color = 0xFFFFE6E2.toInt()
        if (lockMode) canvas.drawText("ΚΛΕΙΔΩΜΑ", cx, cy + radius * 0.88f, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                activePointerId = event.getPointerId(0)
                if (lockMode) {
                    onLockedTap?.invoke()
                    performClick()
                } else {
                    acceptedPress = onPressStart?.invoke() == true
                    if (acceptedPress) { isTransmitting = true; performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // Deliberately keep PTT active even if the finger drifts outside the circle.
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val liftedId = event.getPointerId(event.actionIndex)
                if (!lockMode && liftedId == activePointerId) finishPress()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!lockMode && event.getPointerId(event.actionIndex) == activePointerId) finishPress()
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!lockMode) finishPress()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun finishPress() {
        if (acceptedPress) onPressEnd?.invoke()
        acceptedPress = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        isTransmitting = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** Lightweight mountain silhouette used as a subtle hero backdrop. */
class MountainBackdropView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        paint.shader = LinearGradient(0f, 0f, 0f, h, 0x00101F2E, 0xFF07131F.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        val back = Path().apply { moveTo(0f,h*0.70f); lineTo(w*0.17f,h*0.38f); lineTo(w*0.32f,h*0.61f); lineTo(w*0.50f,h*0.30f); lineTo(w*0.69f,h*0.63f); lineTo(w*0.85f,h*0.40f); lineTo(w,h*0.64f); lineTo(w,h); lineTo(0f,h); close() }
        paint.color = 0xFF13273A.toInt(); canvas.drawPath(back,paint)
        val front = Path().apply { moveTo(0f,h*0.78f); lineTo(w*0.21f,h*0.52f); lineTo(w*0.38f,h*0.76f); lineTo(w*0.59f,h*0.48f); lineTo(w*0.78f,h*0.78f); lineTo(w,h*0.57f); lineTo(w,h); lineTo(0f,h); close() }
        paint.color = 0xFF0B1C2A.toInt(); canvas.drawPath(front,paint)
        paint.color = 0x4478A4B8; paint.strokeWidth = 1.2f; paint.style = Paint.Style.STROKE
        canvas.drawLine(0f,h*0.82f,w,h*0.82f,paint)
        paint.style = Paint.Style.FILL
    }
}

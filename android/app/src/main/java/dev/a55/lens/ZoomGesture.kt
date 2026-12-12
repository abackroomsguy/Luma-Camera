package dev.a55.lens

import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/** Owns a touch stream only after its second pointer lands. Coordinates are window-relative. */
internal class ZoomGesture(
    private val eligible: (Float, Float) -> Boolean,
    private val overWheel: (Float, Float) -> Boolean,
    private val begin: () -> Unit,
    private val scale: (factor:Float, finalSample:Boolean) -> Unit,
    private val drag: (Float) -> Unit,
    private val end: () -> Unit
) {
    private var candidate = false
    private var active = false
    private var a = -1
    private var b = -1
    private var span = 0f
    private var lastX = 0f
    private var dragging = false

    fun dispatch(e: MotionEvent, cancelChild: () -> Unit): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                reset()
                candidate = eligible(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!candidate) return false
                if (!active && !eligible(e.getX(e.actionIndex), e.getY(e.actionIndex))) {
                    candidate = false
                    return false
                }
                if (!active) {
                    cancelChild()
                    active = true
                    begin()
                }
                if (b < 0) rebase(e, -1)
            }
            MotionEvent.ACTION_MOVE -> if (active) {
                val i = e.findPointerIndex(a)
                val j = e.findPointerIndex(b)
                if (i >= 0 && j >= 0) {
                    val distance = distance(e, i, j)
                    if (span > 1f && distance > 1f) scale(distance / span,false)
                    span = distance
                } else if (i >= 0) {
                    val x = e.getX(i)
                    if (dragging) drag(x - lastX)
                    else dragging = overWheel(x, e.getY(i))
                    lastX = x
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (active) {
                val id = e.getPointerId(e.actionIndex)
                if (id == a || id == b) {
                    // The last MOVE may contain display-resampled coordinates.
                    val i=e.findPointerIndex(a)
                    val j=e.findPointerIndex(b)
                    if (i>=0 && j>=0 && span>1f) {
                        val finalSpan=distance(e,i,j)
                        if (finalSpan>1f) scale(finalSpan/span,true)
                    }
                    rebase(e,e.actionIndex)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val consumed = active
                reset()
                return consumed
            }
        }
        return active
    }

    private fun distance(e: MotionEvent, i: Int, j: Int) =
        hypot(e.getX(i) - e.getX(j), e.getY(i) - e.getY(j))

    private fun rebase(e: MotionEvent, exclude: Int) {
        var i = -1
        var j = -1
        for (index in 0 until e.pointerCount) {
            if (index == exclude) continue
            if (i == -1) i = index else { j = index; break }
        }
        a = if (i >= 0) e.getPointerId(i) else -1
        b = if (j >= 0) e.getPointerId(j) else -1
        span = if (j >= 0) distance(e, i, j) else 0f
        if (i >= 0) lastX = e.getX(i)
        dragging = j < 0 && i >= 0 && overWheel(lastX, e.getY(i))
    }

    fun reset() {
        val wasActive = active
        active = false
        candidate = false
        a = -1
        b = -1
        if (wasActive) end()
    }
}

/** Analytic critically damped spring. Retargeting keeps current position and velocity. */
internal class WheelReveal(private val panel: View, private val travel: Float, private val hidden: () -> Unit) :
    Choreographer.FrameCallback {
    private val clock = Choreographer.getInstance()
    private var position = 0.0
    private var velocity = 0.0
    private var target = 0.0
    private var lastNs = 0L
    private var scheduled = false

    fun show(open: Boolean) {
        val next = if (open) 1.0 else 0.0
        if (next == target) return
        target = next
        if (open) panel.visibility = View.VISIBLE
        if (!scheduled) {
            lastNs = System.nanoTime()
            applyPosition()
            scheduled = true
            clock.postFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        val dt = ((frameTimeNanos - lastNs).coerceAtLeast(0L)) * 1e-9
        lastNs = frameTimeNanos
        val omega = 27.0
        val error = position - target
        val slope = velocity + omega * error
        val decay = exp(-omega * dt)
        position = target + (error + slope * dt) * decay
        velocity = (velocity - omega * slope * dt) * decay
        scheduled = abs(position - target) > .001 || abs(velocity) > .03
        if (!scheduled) { position = target; velocity = 0.0 }
        applyPosition()
        if (scheduled) clock.postFrameCallback(this)
        else if (target == 0.0) { panel.visibility = View.GONE; hidden() }
    }

    private fun applyPosition() {
        val amount = position.toFloat().coerceIn(0f, 1f)
        panel.alpha = amount
        panel.translationY = (1f - amount) * travel
    }

    fun clear() {
        clock.removeFrameCallback(this)
        scheduled = false
        position = 0.0
        velocity = 0.0
        target = 0.0
        panel.visibility = View.GONE
        applyPosition()
    }
}

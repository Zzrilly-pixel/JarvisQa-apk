package com.erictech.jarvis.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/** The animated Jarvis indicator. One cheap animator that runs only while something is happening (low-end friendly). */
class OrbView(ctx: Context) : View(ctx) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var phase = 0f
    private var color = Color.parseColor("#2A5B72")
    private var energy = 0f // 0 idle .. 1 speaking
    private var animator: ValueAnimator? = null

    /** state: off | listening | thinking | speaking | live:* | connecting */
    fun setState(state: String) {
        val live = state.startsWith("live:")
        val s = if (live) state.removePrefix("live:") else state
        when (s) {
            "listening" -> { color = Color.parseColor("#37E0A0"); energy = 0.35f }
            "thinking", "connecting" -> { color = Color.parseColor("#FFC24B"); energy = 0.6f }
            "speaking" -> { color = Color.parseColor("#2EC4FF"); energy = 1f }
            "closed", "off" -> { color = Color.parseColor("#2A5B72"); energy = 0f }
            else -> { color = Color.parseColor("#2EC4FF"); energy = 0.2f }
        }
        if (energy > 0f) startAnim() else stopAnim()
        invalidate()
    }

    private fun startAnim() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1800; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun stopAnim() { animator?.cancel(); animator = null }

    override fun onDetachedFromWindow() { stopAnim(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val base = minOf(width, height) / 2f * 0.55f
        val pulse = 1f + energy * 0.12f * sin(phase * 2f * Math.PI.toFloat())
        for (i in 0..2) {
            val r = base * (1f + i * 0.22f) * pulse
            ring.color = color; ring.alpha = 160 - i * 50
            c.drawCircle(cx, cy, r, ring)
        }
        core.color = color; core.alpha = 230
        c.drawCircle(cx, cy, base * 0.45f * pulse, core)
    }
}

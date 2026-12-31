// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** A glowing sphere of drifting particles, like the PlayStation Portal's home screen. Only animates while visible. */
class PortalOrbView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null): View(context, attrs)
{
	enum class Mode(val speed: Float, val glow: Float) { DIM(0.05f, 0.55f), IDLE(0.12f, 1f), BUSY(1.1f, 1.5f) }

	var mode = Mode.IDLE
		set(value)
		{
			field = value
			invalidate()
		}

	private class Particle(val x: Float, val y: Float, val z: Float, val size: Float, val phase: Float)

	private val particles = Random(7).let { rnd ->
		fun point(): FloatArray
		{
			val z = rnd.nextFloat() * 2 - 1
			val a = rnd.nextFloat() * 2 * PI.toFloat()
			val r = kotlin.math.sqrt(1 - z * z)
			return floatArrayOf(r * cos(a), z, r * sin(a))
		}
		val clusters = List(9) { point() }
		List(PARTICLES) { i ->
			val p = point()
			if(i % 5 < 2) // some gather in clusters
			{
				val c = clusters[i % clusters.size]
				for(k in 0..2) p[k] = c[k] + p[k] * 0.28f
				val n = kotlin.math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2])
				for(k in 0..2) p[k] /= n
			}
			Particle(p[0], p[1], p[2], if(i % 24 == 0) 3.2f + rnd.nextFloat() * 1.6f else 0.8f + rnd.nextFloat() * 1.1f, rnd.nextFloat() * 6.28f)
		}
	}

	private val density = resources.displayMetrics.density
	private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG)
	private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
		style = Paint.Style.STROKE
		strokeWidth = density
		color = 0x403A35B0
	}
	private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
	private val spritePaint = Paint(Paint.FILTER_BITMAP_FLAG)
	private val rect = RectF()
	private val sprite = Bitmap.createBitmap(SPRITE, SPRITE, Bitmap.Config.ARGB_8888).also {
		val c = SPRITE / 2f
		Canvas(it).drawCircle(c, c, c, Paint(Paint.ANTI_ALIAS_FLAG).apply {
			shader = RadialGradient(c, c, c, intArrayOf(0xFFE4E4FF.toInt(), 0xFF5B5BFF.toInt(), 0x552020FF, 0x000000FF),
				floatArrayOf(0f, 0.22f, 0.5f, 1f), Shader.TileMode.CLAMP)
		})
	}

	private var cx = 0f
	private var cy = 0f
	private var radius = 0f
	private var angle = 0f
	private var speed = Mode.IDLE.speed
	private var glow = Mode.IDLE.glow
	private var lastMs = 0L

	override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int)
	{
		cx = w / 2f
		cy = h * 0.46f
		radius = min(w * 0.42f, h * 0.40f)
		discPaint.shader = RadialGradient(cx, cy, radius.coerceAtLeast(1f), intArrayOf(0xFF120D33.toInt(), 0xFF140F3C.toInt(), 0xFF1D1658.toInt()),
			floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP)
		glowPaint.shader = RadialGradient(cx, cy, (radius * GLOW).coerceAtLeast(1f), intArrayOf(0xA0341FC8.toInt(), 0x80291AA8.toInt(), 0x22160E60, 0x00080420),
			floatArrayOf(0f, 1f / GLOW, 0.75f, 1f), Shader.TileMode.CLAMP)
	}

	override fun onDraw(canvas: Canvas)
	{
		val now = SystemClock.uptimeMillis()
		val dt = if(lastMs == 0L) 0f else ((now - lastMs) / 1000f).coerceAtMost(0.1f)
		lastMs = now
		speed += (mode.speed - speed) * min(1f, dt * 2f)
		glow += (mode.glow - glow) * min(1f, dt * 2f)
		angle += speed * dt

		val t = now % 1_000_000 / 1000f
		val breathe = 1f + 0.08f * sin(t * if(mode == Mode.BUSY) 3f else 0.8f)
		glowPaint.alpha = (165 * glow * breathe).toInt().coerceIn(0, 255)
		canvas.drawCircle(cx, cy, radius * GLOW, glowPaint)
		canvas.drawCircle(cx, cy, radius, discPaint)
		canvas.drawCircle(cx, cy, radius, rimPaint)

		val sa = sin(angle)
		val ca = cos(angle)
		for(p in particles)
		{
			val x = p.x * ca + p.z * sa
			val z = -p.x * sa + p.z * ca
			val y = p.y * TILT_COS - z * TILT_SIN
			val depth = (p.y * TILT_SIN + z * TILT_COS) * 0.5f + 0.5f // 0 = back, 1 = front
			val twinkle = 0.75f + 0.25f * sin(t * 1.7f + p.phase)
			spritePaint.alpha = (255 * (0.25f + 0.75f * depth) * twinkle * glow.coerceAtMost(1f)).toInt().coerceIn(0, 255)
			val r = p.size * density * (0.9f + 0.9f * depth) * 1.5f
			val px = cx + x * radius * 0.98f
			val py = cy + y * radius * 0.98f
			rect.set(px - r, py - r, px + r, py + r)
			canvas.drawBitmap(sprite, null, rect, spritePaint)
		}
		if(isShown)
			postInvalidateOnAnimation()
		else
			lastMs = 0L
	}

	override fun onAttachedToWindow()
	{
		super.onAttachedToWindow()
		// Let the glow fade out behind the toolbar instead of being cut off at the edge of the page
		var p = parent
		while(p is android.view.ViewGroup)
		{
			p.clipChildren = false
			p.clipToPadding = false
			p = p.parent
		}
	}

	override fun onVisibilityAggregated(isVisible: Boolean)
	{
		super.onVisibilityAggregated(isVisible)
		if(isVisible)
			invalidate()
	}

	private companion object
	{
		const val PARTICLES = 260
		const val SPRITE = 64
		const val GLOW = 1.9f
		val TILT_SIN = sin(0.35f)
		val TILT_COS = cos(0.35f)
	}
}

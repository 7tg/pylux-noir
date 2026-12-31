// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import android.content.*
import android.graphics.*
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.BatteryManager
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import com.pylux.stream.R

/** Wi-Fi, battery and time, for screens that hide the system status bar. */
class PortalStatusView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null): LinearLayout(context, attrs)
{
	private val dp = resources.displayMetrics.density
	private val wifi = ImageView(context).apply { setImageResource(R.drawable.ic_portal_wifi) }
	private val percent = label(TextView(context))
	private val battery = BatteryView(context)

	init
	{
		gravity = Gravity.CENTER_VERTICAL
		add(wifi, 20, 20, 0)
		add(percent, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 18)
		add(battery, 24, 13, 6)
		add(label(TextClock(context)), LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 18)
	}

	private fun <T: TextView> label(view: T) = view.apply {
		setTextColor(Color.WHITE)
		setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
		includeFontPadding = false
	}

	private fun add(view: View, w: Int, h: Int, start: Int)
	{
		fun px(v: Int) = if(v > 0) (v * dp).toInt() else v
		addView(view, LayoutParams(px(w), px(h)).apply { marginStart = px(start) })
	}

	private val receiver = object: BroadcastReceiver() {
		override fun onReceive(c: Context, intent: Intent)
		{
			if(intent.action != Intent.ACTION_BATTERY_CHANGED)
				return
			val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
			percent.text = context.getString(R.string.portal_battery_percent, level)
			battery.set(level, intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
		}
	}

	private fun updateNetwork()
	{
		wifi.alpha = if(connectivity.activeNetwork != null) 1f else 0.3f
	}

	private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
	private val networkCallback = object: ConnectivityManager.NetworkCallback() {
		override fun onAvailable(network: Network) { post { updateNetwork() } }
		override fun onLost(network: Network) { post { updateNetwork() } }
	}

	override fun onAttachedToWindow()
	{
		super.onAttachedToWindow()
		context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
		connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), networkCallback)
		updateNetwork()
	}

	override fun onDetachedFromWindow()
	{
		super.onDetachedFromWindow()
		context.unregisterReceiver(receiver)
		connectivity.unregisterNetworkCallback(networkCallback)
	}

	private class BatteryView(context: Context): View(context)
	{
		private var level = 0
		private var charging = false
		private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
		private val dp = resources.displayMetrics.density

		fun set(level: Int, charging: Boolean)
		{
			this.level = level
			this.charging = charging
			invalidate()
		}

		override fun onDraw(canvas: Canvas)
		{
			val w = width - 3 * dp
			val h = height.toFloat()
			paint.color = Color.WHITE
			paint.style = Paint.Style.STROKE
			paint.strokeWidth = 1.5f * dp
			canvas.drawRoundRect(dp, dp, w - dp, h - dp, 2.5f * dp, 2.5f * dp, paint)
			paint.style = Paint.Style.FILL
			canvas.drawRoundRect(w, h * 0.3f, w + 2 * dp, h * 0.7f, dp, dp, paint)
			paint.color = when
			{
				charging -> 0xFF3DDC84.toInt()
				level <= 15 -> 0xFFFF5252.toInt()
				else -> Color.WHITE
			}
			val inset = 3f * dp
			canvas.drawRect(inset, inset, inset + (w - 2 * inset) * level / 100f, h - inset, paint)
		}
	}
}

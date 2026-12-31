// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import com.metallic.chiaki.common.DiscoveredDisplayHost
import com.metallic.chiaki.common.DisplayHost
import com.metallic.chiaki.common.PsnDisplayHost
import com.metallic.chiaki.lib.DiscoveryHost
import com.pylux.stream.R
import com.pylux.stream.databinding.ViewPortalHomeBinding

/** The Remote Play tab of the portal layout: one console at a time, connect with a single press. */
class PortalHome(private val views: ViewPortalHomeBinding, private val connect: (DisplayHost) -> Unit,
	private val wakeUp: (DisplayHost) -> Unit, private val openMenu: () -> Unit)
{
	private companion object
	{
		const val WAKE_TIMEOUT_MS = 60_000L
		// Discovery answers a little before Remote Play accepts connections
		const val WAKE_SETTLE_MS = 3_000L
		const val WAKE_REPEAT_MS = 5_000L
	}

	private val context = views.root.context
	private val handler = Handler(Looper.getMainLooper())
	private var hosts = listOf<DisplayHost>()
	private var searching = false
	private var selectedKey: String? = null
	private var wakingKey: String? = null
	private var wakeFailed = false

	val selected get() = hosts.find { it.portalKey == selectedKey } ?: hosts.firstOrNull()

	init
	{
		views.root.isVisible = true
		views.connect.setOnClickListener { activate() }
		views.orbTouch.setOnClickListener { activate() }
		views.previous.setOnClickListener { page(-1) }
		views.next.setOnClickListener { page(1) }
	}

	fun update(all: List<DisplayHost>, searching: Boolean)
	{
		hosts = portalHosts(all)
		this.searching = searching
		val host = selected
		if(host != null && host.portalKey == wakingKey && host.state == DiscoveryHost.State.READY)
		{
			handler.removeCallbacksAndMessages(null)
			handler.postDelayed({
				wakingKey = null
				selected?.takeIf { it.portalKey == host.portalKey }?.let(connect)
				render()
			}, WAKE_SETTLE_MS)
		}
		render()
	}

	fun page(by: Int)
	{
		if(hosts.size < 2)
			return
		cancelWake()
		selectedKey = hosts[(hosts.indexOf(selected) + by + hosts.size) % hosts.size].portalKey
		render()
	}

	fun activate()
	{
		val host = selected ?: return openMenu()
		if(host.portalKey == wakingKey)
		{
			cancelWake()
			return render()
		}
		if(!host.isRegistered || host.state != DiscoveryHost.State.STANDBY)
			return connect(host)
		wakingKey = host.portalKey
		wakeFailed = false
		val until = android.os.SystemClock.uptimeMillis() + WAKE_TIMEOUT_MS
		handler.post(object: Runnable {
			override fun run()
			{
				if(android.os.SystemClock.uptimeMillis() > until)
				{
					cancelWake()
					wakeFailed = true
					return render()
				}
				wakeUp(host)
				handler.postDelayed(this, WAKE_REPEAT_MS)
			}
		})
		render()
	}

	/** Also called when the screen is left, so a console waking up later doesn't start a stream. */
	fun cancelWake()
	{
		handler.removeCallbacksAndMessages(null)
		wakingKey = null
		wakeFailed = false
	}

	private val DisplayHost.state get() = (this as? DiscoveredDisplayHost)?.discoveredHost?.state

	private fun render()
	{
		val host = selected
		val waking = host != null && host.portalKey == wakingKey
		val name = host?.name ?: host?.host.orEmpty()
		views.title.text = when
		{
			host == null -> context.getString(R.string.portal_no_console)
			host.isRegistered -> context.getString(R.string.portal_connect_to, name)
			else -> context.getString(R.string.portal_pair_with, name)
		}
		val game = (host as? DiscoveredDisplayHost)?.discoveredHost?.runningAppName
		val (color, status) = when
		{
			host == null -> 0xFF8A8D99.toInt() to context.getString(if(searching) R.string.portal_searching else R.string.portal_search_off)
			waking -> 0xFFF5A623.toInt() to context.getString(R.string.portal_waking)
			wakeFailed -> 0xFFFF5252.toInt() to context.getString(R.string.portal_wake_failed)
			!host.isRegistered -> 0xFF8A8D99.toInt() to context.getString(R.string.portal_not_paired)
			host is PsnDisplayHost -> 0xFF6E7BFF.toInt() to context.getString(R.string.portal_internet)
			host.state == DiscoveryHost.State.READY -> 0xFF3DDC84.toInt() to
				(if(game.isNullOrEmpty()) context.getString(R.string.portal_ready) else context.getString(R.string.portal_playing, game))
			host.state == DiscoveryHost.State.STANDBY -> 0xFFF5A623.toInt() to context.getString(R.string.portal_rest_mode)
			else -> 0xFF8A8D99.toInt() to context.getString(R.string.portal_paired)
		}
		views.status.text = status
		views.statusDot.setColorFilter(color)
		views.connect.setText(when
		{
			host == null -> R.string.portal_add
			waking -> R.string.portal_cancel
			host.isRegistered -> R.string.portal_connect
			else -> R.string.portal_pair
		})
		views.orb.mode = when
		{
			waking -> PortalOrbView.Mode.BUSY
			host == null || !host.isRegistered -> PortalOrbView.Mode.DIM
			else -> PortalOrbView.Mode.IDLE
		}
		views.previous.isInvisible = hosts.size < 2
		views.next.isInvisible = hosts.size < 2
		renderKeyGuide()
	}

	private fun renderKeyGuide()
	{
		val dp = context.resources.displayMetrics.density
		views.keyGuide.removeAllViews()
		if(context.resources.configuration.screenWidthDp < 600)
			return // no room next to the button
		fun text(value: String, key: Boolean, start: Int) = TextView(context).apply {
			text = value
			gravity = Gravity.CENTER
			textSize = if(key) 11f else 14f
			setTextColor(if(key) 0xFF101014.toInt() else Color.WHITE)
			if(key)
			{
				setBackgroundResource(R.drawable.portal_key)
				setPadding((5 * dp).toInt(), dp.toInt(), (5 * dp).toInt(), dp.toInt())
				typeface = android.graphics.Typeface.DEFAULT_BOLD
			}
			views.keyGuide.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
				.apply { marginStart = (start * dp).toInt() })
		}
		fun hint(keys: List<String>, label: Int)
		{
			keys.forEachIndexed { i, k -> text(k, true, if(i > 0) 4 else if(views.keyGuide.childCount > 0) 22 else 0) }
			text(context.getString(label), false, 8)
		}
		hint(listOf("L1", "R1"), R.string.portal_key_tabs)
		if(hosts.size > 1)
			hint(listOf("\u25C0", "\u25B6"), R.string.portal_key_console)
		hint(listOf("\u25B3"), R.string.portal_key_options)
	}
}

// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Rect
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.widget.*
import androidx.annotation.DrawableRes
import com.pylux.stream.R
import kotlin.math.roundToInt

/** One row of [PortalMenu]. A row with [slider] changes with left/right instead of being clicked. */
class PortalMenuItem(
	@DrawableRes val icon: Int,
	val title: String,
	val subtitle: (() -> String)? = null,
	val closes: Boolean = true,
	val slider: PortalSlider? = null,
	val action: () -> Unit = {})

class PortalSlider(val get: () -> Float, val set: (Float) -> Unit)
class PortalMenuSection(val title: String, val items: List<PortalMenuItem>)

/**
 * The quick menu: a panel on the right, for touch and gamepad. It tracks its own selection rather than
 * using view focus, because while streaming the gamepad may be claimed by DualSenseUsb, in which case
 * its buttons arrive through [handleKey] and not as Android key events.
 */
class PortalMenu(private val activity: Activity, private val sections: List<PortalMenuSection>): Dialog(activity, R.style.PortalMenu)
{
	private class Row(val item: PortalMenuItem, val view: View, val subtitle: TextView?, val seekBar: SeekBar?)

	private val rows = mutableListOf<Row>()
	private var selected = 0
	private val dp = activity.resources.displayMetrics.density
	private fun px(v: Int) = (v * dp).roundToInt()

	init
	{
		val list = LinearLayout(activity).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(px(18), px(16), px(18), px(20))
		}
		list.addView(PortalStatusView(activity).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL },
			LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(24)))
		for(section in sections)
		{
			if(section.items.isEmpty())
				continue
			list.addView(text(section.title, 15f), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
				topMargin = px(16)
				bottomMargin = px(4)
			})
			for(item in section.items)
				addRow(list, item)
		}
		setContentView(ScrollView(activity).apply {
			isVerticalScrollBarEnabled = false
			isFocusable = false // else Android tints the whole panel as focused
			addView(list)
		})
		setCanceledOnTouchOutside(true)
		window?.apply {
			setGravity(Gravity.END)
			val screen = activity.resources.displayMetrics.widthPixels
			setLayout(px(350).coerceAtMost((screen * 0.85f).toInt()), WindowManager.LayoutParams.MATCH_PARENT)
		}
		setOnKeyListener { _, code, event -> handleKey(code, event.action == KeyEvent.ACTION_DOWN) }
		select(0)
		refresh()
	}

	private fun text(value: String, size: Float) = TextView(activity).apply {
		text = value
		setTextColor(Color.WHITE)
		setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
		maxLines = 1
		ellipsize = TextUtils.TruncateAt.END
	}

	private fun addRow(list: LinearLayout, item: PortalMenuItem)
	{
		val index = rows.size
		val row = LinearLayout(activity).apply {
			gravity = Gravity.CENTER_VERTICAL
			setPadding(px(18), 0, px(18), 0)
			contentDescription = item.title
		}
		row.addView(ImageView(activity).apply {
			setImageResource(item.icon)
			setColorFilter(Color.WHITE)
		}, LinearLayout.LayoutParams(px(26), px(26)))
		var subtitle: TextView? = null
		var seekBar: SeekBar? = null
		if(item.slider != null)
		{
			seekBar = SeekBar(activity).apply {
				max = 100
				isFocusable = false
				progressTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
				thumbTintList = progressTintList
				setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
					override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean)
					{
						if(fromUser)
							item.slider.set(progress / 100f)
					}
					override fun onStartTrackingTouch(bar: SeekBar) = select(index)
					override fun onStopTrackingTouch(bar: SeekBar) {}
				})
			}
			row.addView(seekBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(8) })
		}
		else
		{
			val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
			texts.addView(text(item.title, 16f))
			if(item.subtitle != null)
				subtitle = text("", 13f).also {
					it.setTextColor(0xFFA9ABB5.toInt())
					texts.addView(it)
				}
			row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(20) })
			row.setOnClickListener {
				select(index)
				activate()
			}
			row.isFocusable = false // the menu draws its own selection
		}
		list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(58)).apply { topMargin = px(8) })
		rows.add(Row(item, row, subtitle, seekBar))
	}

	private fun select(index: Int)
	{
		selected = index
		rows.forEachIndexed { i, row -> row.view.setBackgroundResource(if(i == index) R.drawable.portal_row_selected else R.drawable.portal_row) }
		rows.getOrNull(index)?.view?.let { it.requestRectangleOnScreen(Rect(0, -px(40), it.width, it.height + px(16)), false) }
	}

	private fun refresh() = rows.forEach {
		it.subtitle?.text = it.item.subtitle?.invoke()
		it.seekBar?.progress = ((it.item.slider?.get?.invoke() ?: 0f) * 100).roundToInt()
	}

	private fun activate()
	{
		val item = rows.getOrNull(selected)?.item ?: return
		if(item.slider != null)
			return
		if(item.closes)
			dismiss()
		item.action()
		refresh()
	}

	/** Returns true if the key belongs to the menu. */
	fun handleKey(code: Int, down: Boolean): Boolean
	{
		when(code)
		{
			KeyEvent.KEYCODE_DPAD_UP -> if(down && selected > 0) select(selected - 1)
			KeyEvent.KEYCODE_DPAD_DOWN -> if(down && selected < rows.size - 1) select(selected + 1)
			KeyEvent.KEYCODE_DPAD_LEFT -> if(down) slide(-0.05f)
			KeyEvent.KEYCODE_DPAD_RIGHT -> if(down) slide(0.05f)
			// On release, so that the press can't reach whatever is behind the menu
			KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if(!down) activate()
			KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if(!down) dismiss()
			else -> return false
		}
		return true
	}

	private fun slide(by: Float)
	{
		val slider = rows.getOrNull(selected)?.item?.slider ?: return
		slider.set((slider.get() + by).coerceIn(0f, 1f))
		refresh()
	}

	override fun show()
	{
		// Without this the system bars flash in when the dialog takes focus
		window?.setFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
		super.show()
		@Suppress("DEPRECATION")
		window?.decorView?.systemUiVisibility = activity.window.decorView.systemUiVisibility
		window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
	}

	companion object
	{
		/** Chosen in the menu; applies to Pylux's screens only, until the app is closed. */
		private var brightness: Float? = null

		fun applyBrightness(activity: Activity)
		{
			val value = brightness ?: return
			activity.window.attributes = activity.window.attributes.apply { screenBrightness = value.coerceAtLeast(0.01f) }
		}

		fun brightnessItem(activity: Activity) = PortalMenuItem(R.drawable.ic_portal_brightness, activity.getString(R.string.portal_brightness), closes = false,
			slider = PortalSlider(
				get = { brightness ?: (Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f) },
				set = {
					brightness = it
					applyBrightness(activity)
				}))
	}
}

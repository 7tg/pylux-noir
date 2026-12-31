// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.stream

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import androidx.appcompat.app.AlertDialog
import com.metallic.chiaki.common.ext.alertDialogBuilder
import com.metallic.chiaki.common.ext.isTv
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.graphics.Matrix
import android.net.wifi.WifiManager
import android.os.*
import android.util.Log
import android.util.Rational
import android.view.*
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.*

import com.pylux.stream.R
import com.metallic.chiaki.common.DonationPromptCoordinator
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.ext.viewModelFactory
import com.pylux.stream.databinding.ActivityStreamBinding
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.stream.gpu.AdrenoExt
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.lib.StreamMetrics
import com.metallic.chiaki.portal.PortalMenu
import com.metallic.chiaki.portal.PortalMenuItem
import com.metallic.chiaki.portal.PortalMenuSection
import com.metallic.chiaki.portal.PortalOrbView
import com.metallic.chiaki.session.DualSenseUsb
import com.metallic.chiaki.session.StreamStateConnected
import com.metallic.chiaki.session.StreamStateConnecting
import com.metallic.chiaki.session.StreamStateCreateError
import com.metallic.chiaki.session.StreamStateIdle
import com.metallic.chiaki.session.StreamStateLoginPinRequest
import com.metallic.chiaki.session.StreamStateQuit
import com.metallic.chiaki.session.StreamState
import com.metallic.chiaki.touchcontrols.DefaultTouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchControlsFragment
import com.metallic.chiaki.touchcontrols.TouchpadOnlyFragment
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.rxkotlin.addTo
import java.util.Locale
import kotlin.math.min

private sealed class DialogContents
private object StreamQuitDialog: DialogContents()
private object CreateErrorDialog: DialogContents()
private object PinRequestDialog: DialogContents()

class StreamActivity : AppCompatActivity(), View.OnSystemUiVisibilityChangeListener
{
	companion object
	{
		const val EXTRA_CONNECT_INFO = "connect_info"
		private const val HIDE_UI_TIMEOUT_MS = 4000L
		// libchiaki refreshes all overlay metrics once per second (from the periodic
		// CONNECTIONQUALITY message), so polling faster only re-reads stale values.
		private const val STATS_POLL_INTERVAL_MS = 1000L
	}

	private lateinit var viewModel: StreamViewModel
	private lateinit var binding: ActivityStreamBinding

	private val uiVisibilityHandler = Handler()

	/** Lightweight poll that refreshes the stats overlay only while it is toggled on
	 *  and the session is connected. Reposts itself; no work happens when stopped. */
	private val statsHandler = Handler(Looper.getMainLooper())
	private var statsPolling = false
	/** Previous cumulative dropped-frame total, so the overlay can show drops *this tick*
	 *  (per poll = per second) instead of an ever-climbing lifetime total. -1 = uninitialized. */
	private var lastDroppedFrames = -1L
	private val statsRunnable = object : Runnable {
		override fun run() {
			updateStatsOverlay()
			if (statsPolling)
				statsHandler.postDelayed(this, STATS_POLL_INTERVAL_MS)
		}
	}

	/** Tracks whether the activity is in the stopped state (between onStop and onStart).
	 *  Used to detect PiP dismissal: onStop fires while pip=true (so cleanup is skipped),
	 *  then onPictureInPictureModeChanged(false) fires — at that point we check this
	 *  flag to know we need to shut down the session. */
	private var activityStopped = false

	/** Saved control state before entering PiP, so we can restore when exiting PiP */
	private var savedOnScreenControlsEnabled = false
	private var savedTouchpadOnlyEnabled = false

	private lateinit var donationCoordinator: DonationPromptCoordinator
	/** [SystemClock.elapsedRealtime] when this session entered [StreamStateConnected]; 0 if not connected. */
	private var connectedAtElapsedRealtime: Long = 0L

	/** Refresh rate the surface hint targets: the mode requested for the window, or the active rate
	 *  when no higher mode exists (the switch is asynchronous and may be refused). */
	private var requestedRefreshRate = 60f

	private fun wantsHighRefresh() = !isTv() && (viewModel.preferences.preferHighRefresh || viewModel.preferences.frameGenerationEnabled)

	private fun applyDisplayModePreference()
	{
		if(!wantsHighRefresh()) return
		requestedRefreshRate = DisplayModeHelper.applyHighestRefresh(this)
	}

	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)

		val connectInfo = intent.getParcelableExtra<ConnectInfo>(EXTRA_CONNECT_INFO)
		if(connectInfo == null)
		{
			finish()
			return
		}

		viewModel = ViewModelProvider(this, viewModelFactory {
			StreamViewModel(application, connectInfo)
		})[StreamViewModel::class.java]

		donationCoordinator = DonationPromptCoordinator.forStream(this, viewModel)

		viewModel.input.observe(this)

		portalLayout = viewModel.preferences.portalLayout && !isTv()
		// Before the session starts, which decides by this who gets Create + Options
		viewModel.input.quickMenuCallback = if(portalLayout) this::openQuickMenu else null

		binding = ActivityStreamBinding.inflate(layoutInflater)
		setContentView(binding.root)
		applyDisplayModePreference()
		binding.surfaceView.holder.addCallback(object: SurfaceHolder.Callback {
			override fun surfaceCreated(holder: SurfaceHolder) {}
			override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int)
			{
				if(wantsHighRefresh())
					DisplayModeHelper.hintSurfaceFrameRate(holder.surface, requestedRefreshRate)
			}
			override fun surfaceDestroyed(holder: SurfaceHolder) {}
		})
		window.decorView.setOnSystemUiVisibilityChangeListener(this)

		viewModel.onScreenControlsEnabled.observe(this, Observer {
			if(binding.onScreenControlsSwitch.isChecked != it)
				binding.onScreenControlsSwitch.isChecked = it
			if(binding.onScreenControlsSwitch.isChecked)
				binding.touchpadOnlySwitch.isChecked = false
		})
		binding.onScreenControlsSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setOnScreenControlsEnabled(isChecked)
			showOverlay()
		}

		viewModel.touchpadOnlyEnabled.observe(this, Observer {
			if(binding.touchpadOnlySwitch.isChecked != it)
				binding.touchpadOnlySwitch.isChecked = it
			if(binding.touchpadOnlySwitch.isChecked)
				binding.onScreenControlsSwitch.isChecked = false
		})
		binding.touchpadOnlySwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.setTouchpadOnlyEnabled(isChecked)
			showOverlay()
		}

		binding.displayModeToggle.addOnButtonCheckedListener { _, _, _ ->
			adjustStreamViewAspect()
			showOverlay()
		}

		// Disconnect button to exit stream
		binding.disconnectButton.setOnClickListener {
			finish()
		}

		// Performance stats overlay toggle (mirrors Qt's in-stream stats overlay).
		binding.statsSwitch.isChecked = viewModel.preferences.streamStatsOverlayEnabled
		binding.statsSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.preferences.streamStatsOverlayEnabled = isChecked
			updateStatsVisibility()
			showOverlay()
		}

		// Live GPU toggles: persisted like the settings screen and applied to the running renderer.
		// They only do something while the GPU path is attached (see updateGpuSwitches).
		binding.upscalingSwitch.isChecked = viewModel.preferences.gpuUpscalingEnabled
		binding.upscalingSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.preferences.gpuUpscalingEnabled = isChecked
			viewModel.session.setGpuUpscaling(isChecked)
			showOverlay()
		}
		binding.frameGenSwitch.isChecked = viewModel.preferences.frameGenerationEnabled
		binding.frameGenSwitch.setOnCheckedChangeListener { _, isChecked ->
			viewModel.preferences.frameGenerationEnabled = isChecked
			viewModel.session.setGpuFrameGeneration(isChecked)
			showOverlay()
		}
		updateGpuSwitches()

		// Handle back button — on TV show a disconnect confirmation dialog; on touch show the overlay
		onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				if (isTv()) {
					alertDialogBuilder()
						.setMessage("Disconnect from stream?")
						.setPositiveButton("Disconnect") { _, _ -> finish() }
						.setNegativeButton("Cancel", null)
						.show()
				} else {
					if(portalLayout) openQuickMenu() else showOverlay()
				}
			}
		})

		//viewModel.session.attachToTextureView(textureView)
		viewModel.session.attachToSurfaceView(binding.surfaceView)
		viewModel.session.state.observe(this, Observer { this.stateChanged(it) })
		// OPTIONS+SHARE chord fired -> surface the in-stream menu (parity with Qt/iOS).
		// Seed from the current token so LiveData's replay on every (re)subscription --
		// including each rotation/config-change, since the session lives in the ViewModel
		// and survives -- does NOT re-show the overlay for an old chord. Only a strictly
		// newer token opens the menu.
		var lastMenuRequest = viewModel.session.menuRequest.value ?: 0
		viewModel.session.menuRequest.observe(this, Observer {
			if (it > lastMenuRequest) showOverlay()
			lastMenuRequest = it
		})
		adjustStreamViewAspect()

		if (isTv() || portalLayout) {
			// On TV: hide the touch-oriented overlay and controls permanently
			binding.overlay.isGone = true
		}

		if(Preferences(this).rumbleEnabled)
		{
			val phoneVibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
			// User-scalable strength (0..500%). Read once at stream start (restart to change);
			// avoids reading SharedPreferences on every rumble event (~80/s).
			val rumbleScale = Preferences(this).rumbleIntensity / 100f
			val deviceFallback = Preferences(this).deviceVibrationFallback
			var lastVibrator: Vibrator? = null
			viewModel.session.rumbleState.observe(this, Observer {
				val usbController = viewModel.session.usbController
				if(usbController?.active == true)
				{
					lastVibrator?.cancel()
					lastVibrator = null
					usbController.rumble((it.left.toInt() * rumbleScale).toInt().coerceIn(0, 255),
						(it.right.toInt() * rumbleScale).toInt().coerceIn(0, 255), it.effectMs)
					return@Observer
				}
				// Prefer the connected controller's own motor over the phone's
				// (resolved per event so controller hotplug just works; the device
				// list is tiny and rumble events are sparse). L/R are averaged into
				// one amplitude because both targets expose a single channel here.
				val cv = controllerVibrator()
				val vibrator = cv ?: phoneVibrator.takeIf { deviceFallback }
				if(vibrator == null)
				{
					lastVibrator?.cancel()
					lastVibrator = null
					return@Observer
				}
				val amplitude = (((it.left.toInt() + it.right.toInt()) / 2) * rumbleScale).toInt().coerceIn(0, 255)
				// Cancel the PREVIOUS target too: when the target switches
				// (controller connects/disconnects mid-rumble), cancelling only the
				// new one would leave the old motor buzzing out its one-shot.
				if(lastVibrator !== vibrator)
					lastVibrator?.cancel()
				lastVibrator = vibrator
				vibrator.cancel()
				if(amplitude == 0)
					return@Observer
				if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
					vibrator.vibrate(VibrationEffect.createOneShot(it.effectMs.toLong(), amplitude))
				else
					vibrator.vibrate(it.effectMs.toLong())
			})
		}
	}

	private val controlsDisposable = CompositeDisposable()

	override fun onAttachFragment(fragment: Fragment)
	{
		super.onAttachFragment(fragment)
		if(fragment is TouchControlsFragment)
		{
			if (isTv()) {
				// Force controls hidden on TV by giving the fragment a LiveData that always emits false
				fragment.onScreenControlsEnabled = androidx.lifecycle.MutableLiveData(false)
				return
			}
			fragment.controllerState
				.subscribe { viewModel.input.touchControllerState = it }
				.addTo(controlsDisposable)
			fragment.onScreenControlsEnabled = viewModel.onScreenControlsEnabled
			if(fragment is TouchpadOnlyFragment)
				fragment.touchpadOnlyEnabled = viewModel.touchpadOnlyEnabled
		}
	}

	// Pointer capture for a physical controller touchpad is normally established
	// on window focus, but a controller (re)connecting MID-STREAM never changes
	// window focus -- without this, a late-connected DualSense touchpad keeps
	// acting as a system mouse. Re-evaluate capture whenever an input device
	// connects or disconnects.
	// "changed" matters too: a Bluetooth reconnect often announces the device
	// before its touchpad source is fully populated.
	private val touchpadCaptureDeviceListener = object: android.hardware.input.InputManager.InputDeviceListener {
		override fun onInputDeviceAdded(deviceId: Int) { updatePhysicalTouchpadCapture() }
		override fun onInputDeviceRemoved(deviceId: Int) { updatePhysicalTouchpadCapture() }
		override fun onInputDeviceChanged(deviceId: Int) { updatePhysicalTouchpadCapture() }
	}

	/** Turns Wi-Fi power save off while streaming; it buffers packets for tens of ms between beacons. */
	private val wifiLock by lazy {
		val mode = if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
			else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
		(applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(mode, "pylux:stream")
			.apply { setReferenceCounted(false) }
	}

	private var usbControllerAsked = false
	private var usbPermissionPending = false

	/** Returns true if a permission dialog was opened; the stream starts once it is answered. */
	private fun requestUsbController(): Boolean
	{
		if(usbPermissionPending)
			return true
		if(usbControllerAsked || viewModel.session.session != null || viewModel.session.usbController == null)
			return false
		usbControllerAsked = true
		usbPermissionPending = DualSenseUsb.requestPermission(applicationContext) { granted ->
			usbPermissionPending = false
			if(!granted)
			{
				viewModel.preferences.dualSenseUsb = false
				Toast.makeText(applicationContext, R.string.dualsense_usb_declined, Toast.LENGTH_LONG).show()
			}
			if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
				viewModel.session.resume()
		}
		return usbPermissionPending
	}

	override fun onResume()
	{
		super.onResume()
		activityStopped = false
		wifiLock.acquire()
		PortalMenu.applyBrightness(this)
		Log.i("StreamActivity", "onResume: pip=$isInPictureInPictureMode session=${viewModel.session.session != null}")
		hideSystemUI()
		applyDisplayModePreference()
		// resume() is safe to call even if session is already running -
		// it returns immediately when session != null
		// The permission dialog pauses this activity and would interrupt the stream, so ask first.
		if(!requestUsbController())
			viewModel.session.resume()
		updateStatsVisibility()
		val inputManager = getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager
		inputManager.registerInputDeviceListener(touchpadCaptureDeviceListener, Handler(Looper.getMainLooper()))
	}

	override fun onPause()
	{
		super.onPause()
		Log.i("StreamActivity", "onPause: pip=$isInPictureInPictureMode finishing=$isFinishing")
		val inputManager = getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager
		inputManager.unregisterInputDeviceListener(touchpadCaptureDeviceListener)
		if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
		{
			binding.surfaceView.releasePointerCapture()
			viewModel.input.releaseCapturedTouchpad()
		}
		// In PiP mode the stream should keep running, so skip pause.
		// isInPictureInPictureMode is the built-in Activity property.
		if (!isInPictureInPictureMode)
		{
			viewModel.session.skipNativeSurfaceCleanup = false
			viewModel.session.pause()
		}
		stopStatsPolling()
		quickMenu?.dismiss()
	}

	override fun onStop()
	{
		super.onStop()
		activityStopped = true
		wifiLock.release()
		Log.i("StreamActivity", "onStop: pip=$isInPictureInPictureMode finishing=$isFinishing")
		// When not in PiP, ensure the session is properly shut down.
		// This handles the normal exit path (redundant with onPause, but safe).
		// When in PiP, onStop fires with pip=true (cleanup deferred to handlePipChanged).
		if (!isInPictureInPictureMode)
		{
			viewModel.session.skipNativeSurfaceCleanup = false
			viewModel.session.pause()
		}
	}

	override fun onDestroy()
	{
		super.onDestroy()
		Log.i("StreamActivity", "onDestroy: finishing=$isFinishing")
		flushStreamTimeSegment()
		donationCoordinator.onDestroy()
		controlsDisposable.dispose()
		uiVisibilityHandler.removeCallbacksAndMessages(null)
		stopStatsPolling()
	}

	override fun onConfigurationChanged(newConfig: Configuration)
	{
		super.onConfigurationChanged(newConfig)
		Log.i("StreamActivity", "onConfigurationChanged: pip=$isInPictureInPictureMode")
	}

	// --- Picture-in-Picture support ---

	override fun onUserLeaveHint()
	{
		super.onUserLeaveHint()
		Log.i("StreamActivity", "onUserLeaveHint")
		enterPipModeIfEnabled()
	}

	private fun enterPipModeIfEnabled()
	{
		if (isTv()) return

		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
		{
			Log.i("StreamActivity", "PiP: not supported (API ${Build.VERSION.SDK_INT})")
			return
		}

		if (!Preferences(this).pipEnabled)
		{
			Log.i("StreamActivity", "PiP: disabled in preferences")
			return
		}

		try {
			// Skip native setSurface(null) during the PiP surface transition -
			// it blocks the decoder. The surface will be recreated at PiP size.
			viewModel.session.skipNativeSurfaceCleanup = true
			val result = enterPictureInPictureMode(
				PictureInPictureParams.Builder()
					.setAspectRatio(Rational(16, 9))
					.build()
			)
			Log.i("StreamActivity", "PiP: enterPictureInPictureMode returned $result")
			if (!result) {
				viewModel.session.skipNativeSurfaceCleanup = false
			}
		} catch (e: Exception) {
			Log.w("StreamActivity", "PiP: failed to enter - ${e.message}")
			viewModel.session.skipNativeSurfaceCleanup = false
		}
	}

	@Suppress("DEPRECATION")
	override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean)
	{
		super.onPictureInPictureModeChanged(isInPictureInPictureMode)
		Log.i("StreamActivity", "onPipChanged(1-param): pip=$isInPictureInPictureMode finishing=$isFinishing")
		handlePipChanged(isInPictureInPictureMode)
	}

	override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration)
	{
		super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
		Log.i("StreamActivity", "onPipChanged(2-param): pip=$isInPictureInPictureMode finishing=$isFinishing")
		// Don't call handlePipChanged here - the 2-param version calls the 1-param version internally
	}

	private fun handlePipChanged(isInPictureInPictureMode: Boolean)
	{
		if (isInPictureInPictureMode)
		{
			// Save current control state before hiding
			savedOnScreenControlsEnabled = viewModel.onScreenControlsEnabled.value ?: false
			savedTouchpadOnlyEnabled = viewModel.touchpadOnlyEnabled.value ?: false

			// Hide all UI elements — PiP window should only show the video
			hideOverlay()
			viewModel.setOnScreenControlsEnabled(false)
			viewModel.setTouchpadOnlyEnabled(false)
			binding.progressBar.isGone = true
			updateStatsVisibility()
		}
		else
		{
			// Exiting PiP - restore normal surface cleanup behavior
			viewModel.session.skipNativeSurfaceCleanup = false

			if (activityStopped)
			{
				// PiP was dismissed (swiped away). onStop already fired with
				// pip=true so it couldn't clean up. Do it now.
				Log.i("StreamActivity", "handlePipChanged: PiP dismissed while stopped, shutting down session")
				viewModel.session.pause()
			}
			else if (!isFinishing)
			{
				// Returning to fullscreen from PiP - restore UI elements
				viewModel.setOnScreenControlsEnabled(savedOnScreenControlsEnabled)
				viewModel.setTouchpadOnlyEnabled(savedTouchpadOnlyEnabled)
				hideOverlay()
				hideSystemUI()
				updateStatsVisibility()
			}
		}
	}

	// --- end PiP ---

	// --- PlayStation Portal layout ---

	private var portalLayout = false
	private var quickMenu: PortalMenu? = null

	private fun updateConnectingScreen(state: StreamState)
	{
		val view = binding.portalConnecting
		view.animate().cancel()
		if(state == StreamStateConnecting)
		{
			binding.portalOrb.mode = PortalOrbView.Mode.BUSY
			view.alpha = 1f
			view.isVisible = true
		}
		else if(state == StreamStateConnected)
			view.animate().alpha(0f).setDuration(350).withEndAction { view.isGone = true }.start()
	}

	private fun openQuickMenu()
	{
		if(quickMenu?.isShowing == true || isFinishing || isInPictureInPictureMode)
			return
		fun onOff(value: () -> Boolean) = { getString(if(value()) R.string.portal_on else R.string.portal_off) }
		fun toggle(icon: Int, title: Int, switch: CompoundButton) =
			PortalMenuItem(icon, getString(title), onOff { switch.isChecked }, closes = false) { switch.isChecked = !switch.isChecked }
		val sizes = listOf(R.id.display_mode_normal_button to R.string.portal_size_fit,
			R.id.display_mode_zoom_button to R.string.portal_size_zoom,
			R.id.display_mode_stretch_button to R.string.portal_size_stretch)
		fun size() = sizes.indexOfFirst { it.first == binding.displayModeToggle.checkedButtonId }.coerceAtLeast(0)

		updateGpuSwitches()
		val stream = listOf(
			PortalMenuItem(R.drawable.ic_gamepad, getString(R.string.portal_menu_control_center)) { viewModel.input.pulseButton(ControllerState.BUTTON_PS, 100) },
			PortalMenuItem(R.drawable.ic_portal_home, getString(R.string.portal_menu_home)) { viewModel.input.pulseButton(ControllerState.BUTTON_PS, 1200) },
			PortalMenuItem(R.drawable.ic_portal_power, getString(R.string.portal_menu_disconnect)) { finish() })
		val quick = listOfNotNull(
			PortalMenu.brightnessItem(this),
			toggle(R.drawable.ic_portal_wifi, R.string.portal_menu_network, binding.statsSwitch),
			toggle(R.drawable.ic_gamepad, R.string.portal_menu_controls, binding.onScreenControlsSwitch),
			toggle(R.drawable.ic_display_normal, R.string.portal_menu_touchpad, binding.touchpadOnlySwitch),
			PortalMenuItem(R.drawable.ic_resolution, getString(R.string.portal_menu_size), { getString(sizes[size()].second) }, closes = false) {
				binding.displayModeToggle.check(sizes[(size() + 1) % sizes.size].first)
			},
			toggle(R.drawable.ic_resolution, R.string.portal_menu_upscaling, binding.upscalingSwitch).takeIf { binding.upscalingSwitch.isEnabled },
			toggle(R.drawable.ic_fps, R.string.portal_menu_framegen, binding.frameGenSwitch).takeIf { binding.frameGenSwitch.isEnabled })
		val menu = PortalMenu(this, listOf(
			PortalMenuSection(getString(R.string.portal_menu_stream), stream),
			PortalMenuSection(getString(R.string.portal_menu_quick), quick)))
		menu.setOnDismissListener {
			viewModel.input.quickMenuKey = null
			quickMenu = null
			hideSystemUI()
		}
		quickMenu = menu
		viewModel.input.quickMenuKey = { code, down -> menu.handleKey(code, down) }
		menu.show()
	}

	private fun reconnect()
	{
		viewModel.session.shutdown()
		viewModel.session.resume()
	}

	private val hideSystemUIRunnable = Runnable { hideSystemUI() }
	private val hideOverlayRunnable = Runnable { hideOverlay() }

	override fun onSystemUiVisibilityChange(visibility: Int)
	{
		if(visibility and View.SYSTEM_UI_FLAG_FULLSCREEN == 0)
			showOverlay()
		else
			hideOverlay()
	}

	/** The GPU toggles are greyed out when the session runs on the direct path (both were off at stream start). */
	private fun updateGpuSwitches()
	{
		val live = viewModel.session.gpuPathActive
		binding.upscalingSwitch.isEnabled = live
		binding.frameGenSwitch.isEnabled = live && AdrenoExt.isFrameExtrapolationSupported()
	}

	private fun showOverlay()
	{
		if(portalLayout)
			return // replaced by the quick menu
		updateGpuSwitches()
		if (isTv()) return  // No touch overlay on TV
		binding.overlay.isVisible = true
		binding.overlay.animate()
			.alpha(1.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.alpha = 1.0f
				}
			})
		uiVisibilityHandler.removeCallbacks(hideSystemUIRunnable)
		uiVisibilityHandler.removeCallbacks(hideOverlayRunnable)
		uiVisibilityHandler.postDelayed(hideSystemUIRunnable, HIDE_UI_TIMEOUT_MS)
		uiVisibilityHandler.postDelayed(hideOverlayRunnable, HIDE_UI_TIMEOUT_MS)
	}

	private fun hideOverlay()
	{
		binding.overlay.animate()
			.alpha(0.0f)
			.setListener(object: AnimatorListenerAdapter()
			{
				override fun onAnimationEnd(animation: Animator)
				{
					binding.overlay.isGone = true
				}
			})
	}

	/** Show/hide the stats overlay and start/stop polling based on the toggle,
	 *  connection state and PiP. Safe to call from any state transition. */
	private fun updateStatsVisibility()
	{
		val show = binding.statsSwitch.isChecked
				&& viewModel.session.state.value == StreamStateConnected
				&& !isInPictureInPictureMode
		if (show)
		{
			binding.statsOverlay.isVisible = true
			if (!statsPolling)
			{
				statsPolling = true
				lastDroppedFrames = -1L // reset so the first tick reads 0, not the lifetime total
				statsHandler.post(statsRunnable)
			}
		}
		else
		{
			stopStatsPolling()
			binding.statsOverlay.isGone = true
		}
	}

	private fun stopStatsPolling()
	{
		statsPolling = false
		statsHandler.removeCallbacks(statsRunnable)
	}

	private fun updateStatsOverlay()
	{
		val m = viewModel.session.metrics() ?: return
		// Drops since the previous tick (≈ per second), not the lifetime total.
		val dropsPerTick = if (lastDroppedFrames < 0L) 0L
			else (m.droppedFrames - lastDroppedFrames).coerceAtLeast(0L)
		lastDroppedFrames = m.droppedFrames
		binding.statsOverlay.text = formatStats(m, dropsPerTick)
	}

	/** Single compact top row with short labels, e.g.
	 *  "4.7 Mbps • PL 1.1% • DF/s 0 • 60 FPS • 90 ms • 1920×1080 HDR → 2560×1440 • out 120 FPS (gen 60, SGSR) • lat 12 ms • 120 Hz". */
	private fun formatStats(m: StreamMetrics, dropsPerTick: Long): String
	{
		val sep = "   •   "
		val parts = mutableListOf<String>()
		parts.add(String.format(Locale.US, "%.1f Mbps", m.bitrateMbps))
		parts.add(String.format(Locale.US, "PL %.1f%%", m.packetLoss * 100.0))
		parts.add("DF/s $dropsPerTick")
		parts.add(String.format(Locale.US, "%.0f FPS", m.fps))
		if (m.rttMs > 0)
			parts.add(String.format(Locale.US, "%.0f ms", m.rttMs))
		val g = viewModel.session.gpuStats
		val ci = viewModel.session.connectInfo
		val hdr = if(ci.ps5 && ci.videoProfile.codec == Codec.CODEC_H265_HDR) " HDR" else ""
		if(g != null && g.outputWidth > 0 && g.outputHeight > 0)
			parts.add("${m.width}×${m.height}$hdr → ${g.outputWidth}×${g.outputHeight}")
		else
			parts.add("${m.width}×${m.height}$hdr")
		g?.let { g ->
			parts.add(String.format(Locale.US, "out %.0f FPS (gen %.0f%s, %s)", g.presentedFps, g.generatedFps,
				if(g.interpolating) " interp" else "", if(g.upscalingActive) "SGSR" else "bilinear"))
			if(g.latencyMs > 0)
				parts.add(String.format(Locale.US, "lat %.0f ms", g.latencyMs))
			parts.add(String.format(Locale.US, "%.0f Hz", DisplayModeHelper.currentRefreshRate(this)))
		}
		return parts.joinToString(sep)
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if(hasFocus)
		{
			hideSystemUI()
			updatePhysicalTouchpadCapture()
		}
	}

	// The system releases pointer capture on its own (e.g. pulling the notification
	// shade) without pausing us; drop any held touchpad touches so a finger can't
	// stay stuck on the virtual pad until the next pause.
	override fun onPointerCaptureChanged(hasCapture: Boolean)
	{
		super.onPointerCaptureChanged(hasCapture)
		if(!hasCapture)
			viewModel.input.releaseCapturedTouchpad()
	}

	/**
	 * The connected gamepad's own vibrator, if it has one. VibratorManager on
	 * API 31+, the legacy InputDevice.vibrator below that. Null when no attached
	 * gamepad can rumble (caller falls back to the phone vibrator).
	 */
	private fun controllerVibrator(): Vibrator?
		= InputDevice.getDeviceIds().asSequence()
			.mapNotNull { InputDevice.getDevice(it) }
			.filter {
				it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
					|| it.sources and InputDevice.SOURCE_CLASS_JOYSTICK == InputDevice.SOURCE_CLASS_JOYSTICK
			}
			.mapNotNull { dev ->
				if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
					dev.vibratorManager.defaultVibrator.takeIf { it.hasVibrator() }
				else
					@Suppress("DEPRECATION") dev.vibrator.takeIf { it.hasVibrator() }
			}
			.firstOrNull()

	/**
	 * Physical controller touchpad (DualSense/DS4) support: Android only delivers
	 * a controller touchpad's absolute finger positions to an app while a view
	 * holds pointer capture (API 26+). Capture is requested only when a gamepad
	 * that actually has a touchpad source is attached, so mice/laptop touchpads
	 * are never hijacked. Re-evaluated on window-focus changes; released in
	 * onPause. Below API 26 the physical pad is unavailable (the on-screen
	 * touchpad overlay remains the touchpad path there).
	 */
	private fun updatePhysicalTouchpadCapture()
	{
		if(Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
			return
		val hasControllerTouchpad = InputDevice.getDeviceIds().any { id ->
			InputDevice.getDevice(id)?.let { dev ->
				dev.sources and InputDevice.SOURCE_TOUCHPAD == InputDevice.SOURCE_TOUCHPAD
					&& (dev.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
						|| dev.sources and InputDevice.SOURCE_CLASS_JOYSTICK == InputDevice.SOURCE_CLASS_JOYSTICK)
			} ?: false
		}
		if(hasControllerTouchpad)
		{
			// Captured pointer events are delivered to the FOCUSED view. A SurfaceView is
			// not focusable by default, so without this the window holds capture (dumpsys
			// shows ABSOLUTE) yet onCapturedPointerEvent never fires and the touchpad keeps
			// acting as a system mouse (the stray cursor). Make it focusable + take focus.
			binding.surfaceView.isFocusableInTouchMode = true
			binding.surfaceView.isFocusable = true
			binding.surfaceView.requestFocus()
			binding.surfaceView.setOnCapturedPointerListener { _, event ->
				viewModel.input.onCapturedPointerEvent(event)
			}
			binding.surfaceView.requestPointerCapture()
		}
		else
		{
			binding.surfaceView.releasePointerCapture()
			viewModel.input.releaseCapturedTouchpad()
		}
	}

	private fun hideSystemUI()
	{
		window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE
				or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
				or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
				or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
				or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
				or View.SYSTEM_UI_FLAG_FULLSCREEN)
	}

	private var dialogContents: DialogContents? = null
	private var dialog: AlertDialog? = null
		set(value)
		{
			field = value
			if(value == null)
				dialogContents = null
		}

	private fun flushStreamTimeSegment()
	{
		if (connectedAtElapsedRealtime == 0L) return
		val delta = SystemClock.elapsedRealtime() - connectedAtElapsedRealtime
		if (delta > 0L)
			viewModel.preferences.addTotalStreamTimeMs(delta)
		connectedAtElapsedRealtime = 0L
	}

	private fun stateChanged(state: StreamState)
	{
		Log.i("StreamActivity", "stateChanged: $state pip=$isInPictureInPictureMode")
		binding.progressBar.visibility = if(state == StreamStateConnecting && !portalLayout) View.VISIBLE else View.GONE
		if(portalLayout)
			updateConnectingScreen(state)
		updateStatsVisibility()

		when(state)
		{
			StreamStateConnected ->
			{
				if (connectedAtElapsedRealtime == 0L)
					connectedAtElapsedRealtime = SystemClock.elapsedRealtime()
				donationCoordinator.scheduleOfferIfEligible()
			}

			StreamStateConnecting ->
			{
				donationCoordinator.cancelScheduledOffer()
			}

			StreamStateIdle ->
			{
				donationCoordinator.cancelScheduledOffer()
				flushStreamTimeSegment()
			}

			is StreamStateQuit ->
			{
				viewModel.session.usbController?.stop() // the dialog needs the gamepad
				quickMenu?.dismiss()
				donationCoordinator.cancelScheduledOffer()
				flushStreamTimeSegment()
				if(dialogContents != StreamQuitDialog)
				{
					if(state.reason.isError)
					{
						dialog?.dismiss()
						val reasonStr = state.reasonString
						val dialog = alertDialogBuilder()
							.setMessage(getString(R.string.alert_message_session_quit, state.reason.toString())
									+ (if(reasonStr != null) "\n$reasonStr" else ""))
							.setPositiveButton(R.string.action_reconnect) { _, _ ->
								dialog = null
								reconnect()
							}
							.setOnCancelListener {
								dialog = null
								finish()
							}
							.setNegativeButton(R.string.action_quit_session) { _, _ ->
								dialog = null
								finish()
							}
							.create()
						dialogContents = StreamQuitDialog
						dialog.show()
					}
					else
						finish()
				}
			}

			is StreamStateCreateError ->
			{
				viewModel.session.usbController?.stop() // the dialog needs the gamepad
				quickMenu?.dismiss()
				donationCoordinator.cancelScheduledOffer()
				flushStreamTimeSegment()
				if(dialogContents != CreateErrorDialog)
				{
					dialog?.dismiss()
					val dialog = alertDialogBuilder()
						.setMessage(getString(R.string.alert_message_session_create_error, state.error.errorCode.toString()))
						.setOnDismissListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ -> }
						.create()
					dialogContents = CreateErrorDialog
					dialog.show()
				}
			}

			is StreamStateLoginPinRequest ->
			{
				donationCoordinator.cancelScheduledOffer()
				flushStreamTimeSegment()
				if(dialogContents != PinRequestDialog)
				{
					dialog?.dismiss()

					val view = layoutInflater.inflate(R.layout.dialog_login_pin, null)
					val pinEditText = view.findViewById<EditText>(R.id.pinEditText)

					val dialog = alertDialogBuilder()
						.setMessage(
							if(state.pinIncorrect)
								R.string.alert_message_login_pin_request_incorrect
							else
								R.string.alert_message_login_pin_request)
						.setView(view)
						.setPositiveButton(R.string.action_login_pin_connect) { _, _ ->
							dialog = null
							viewModel.session.setLoginPin(pinEditText.text.toString())
						}
						.setOnCancelListener {
							dialog = null
							finish()
						}
						.setNegativeButton(R.string.action_quit_session) { _, _ ->
							dialog = null
							finish()
						}
						.create()
					dialogContents = PinRequestDialog
					dialog.show()
				}
			}
		}
	}

	private fun adjustTextureViewAspect(textureView: TextureView)
	{
		val trans = TextureViewTransform(viewModel.session.connectInfo.videoProfile, textureView)
		val resolution = trans.resolutionFor(TransformMode.fromButton(binding.displayModeToggle.checkedButtonId))
		Matrix().also {
			textureView.getTransform(it)
			it.setScale(resolution.width / trans.viewWidth, resolution.height / trans.viewHeight)
			it.postTranslate((trans.viewWidth - resolution.width) * 0.5f, (trans.viewHeight - resolution.height) * 0.5f)
			textureView.setTransform(it)
		}
	}

	private fun adjustSurfaceViewAspect()
	{
		val videoProfile = viewModel.session.connectInfo.videoProfile
		binding.aspectRatioLayout.aspectRatio = videoProfile.width.toFloat() / videoProfile.height.toFloat()
		binding.aspectRatioLayout.mode = TransformMode.fromButton(binding.displayModeToggle.checkedButtonId)
	}

	private fun adjustStreamViewAspect() = adjustSurfaceViewAspect()

	override fun dispatchKeyEvent(event: KeyEvent) = viewModel.input.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
	override fun onGenericMotionEvent(event: MotionEvent) = viewModel.input.onGenericMotionEvent(event) || super.onGenericMotionEvent(event)
}

enum class TransformMode
{
	FIT,
	STRETCH,
	ZOOM;

	companion object
	{
		fun fromButton(displayModeButtonId: Int)
			= when (displayModeButtonId)
			{
				R.id.display_mode_stretch_button -> STRETCH
				R.id.display_mode_zoom_button -> ZOOM
				else -> FIT
			}
	}
}

class TextureViewTransform(private val videoProfile: ConnectVideoProfile, private val textureView: TextureView)
{
	private val contentWidth : Float get() = videoProfile.width.toFloat()
	private val contentHeight : Float get() = videoProfile.height.toFloat()
	val viewWidth : Float get() = textureView.width.toFloat()
	val viewHeight : Float get() = textureView.height.toFloat()
	private val contentAspect : Float get() =  contentHeight / contentWidth

	fun resolutionFor(mode: TransformMode): Resolution
		= when(mode)
		{
			TransformMode.STRETCH -> strechedResolution
			TransformMode.ZOOM -> zoomedResolution
			TransformMode.FIT -> normalResolution
		}

	private val strechedResolution get() = Resolution(viewWidth, viewHeight)

	private val zoomedResolution get() =
		if(viewHeight > viewWidth * contentAspect)
		{
			val zoomFactor = viewHeight / contentHeight
			Resolution(contentWidth * zoomFactor, viewHeight)
		}
		else
		{
			val zoomFactor = viewWidth / contentWidth
			Resolution(viewWidth, contentHeight * zoomFactor)
		}

	private val normalResolution get() =
		if(viewHeight > viewWidth * contentAspect)
			Resolution(viewWidth, viewWidth * contentAspect)
		else
			Resolution(viewHeight / contentAspect, viewHeight)
}


data class Resolution(val width: Float, val height: Float)

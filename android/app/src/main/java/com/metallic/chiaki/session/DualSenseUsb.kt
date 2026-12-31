// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives a DualSense directly over USB while a stream is running: the only way to play adaptive
 * trigger effects on Android, which has no API for them. This covers wired controllers and the
 * PlayStation Portal, whose built-in controller is an internal USB DualSense.
 *
 * Claiming the HID interface detaches the kernel driver, so Android no longer sees a gamepad and
 * all input has to be read here too. Releasing it on [stop] hands the controller back.
 */
class DualSenseUsb(private val context: Context, private val listener: Listener)
{
	/** All calls are made on the main thread. */
	interface Listener
	{
		fun onUsbControllerActive(active: Boolean)
		fun onUsbControllerInput(input: DualSenseInput)
	}

	companion object
	{
		private const val TAG = "DualSenseUsb"
		private const val ACTION_PERMISSION = "com.metallic.chiaki.USB_PERMISSION"
		private const val VENDOR_SONY = 0x054c
		private val PRODUCTS = setOf(0x0ce6, 0x0df2) // DualSense, DualSense Edge
		private const val READ_TIMEOUT_MS = 250
		private const val MAX_FAILED_READS = 4
		private const val MOTION_INTERVAL_NS = 15_000_000L
		// Android grants an "always allow" permission slightly after announcing the device
		private const val ATTACH_RETRIES = 10
		private const val ATTACH_RETRY_MS = 300L

		private fun usbManager(context: Context) = context.getSystemService(Context.USB_SERVICE) as? UsbManager

		private fun findDevice(context: Context): UsbDevice? =
			usbManager(context)?.deviceList?.values?.find { it.vendorId == VENDOR_SONY && it.productId in PRODUCTS && hidInterface(it) != null }

		private fun hidInterface(device: UsbDevice) = (0 until device.interfaceCount).map { device.getInterface(it) }
			.find { it.interfaceClass == UsbConstants.USB_CLASS_HID && endpoint(it, UsbConstants.USB_DIR_IN) != null && endpoint(it, UsbConstants.USB_DIR_OUT) != null }

		private fun endpoint(iface: UsbInterface, direction: Int) = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
			.find { it.type == UsbConstants.USB_ENDPOINT_XFER_INT && it.direction == direction }

		/**
		 * Asks for USB access if a DualSense is attached and not yet allowed. Returns false if there is
		 * nothing to ask; otherwise [onResult] is called once with the answer.
		 */
		fun requestPermission(context: Context, onResult: (Boolean) -> Unit): Boolean
		{
			val manager = usbManager(context) ?: return false
			val device = findDevice(context) ?: return false
			if(manager.hasPermission(device))
				return false
			// Lets the dialog offer to remember the answer. Off until now, because Android would
			// otherwise suggest this app whenever a DualSense is plugged in.
			setAttachActivityEnabled(context, true)
			val receiver = object: BroadcastReceiver() {
				override fun onReceive(c: Context, intent: Intent)
				{
					context.unregisterReceiver(this)
					val granted = manager.hasPermission(device)
					if(!granted)
						setAttachActivityEnabled(context, false)
					onResult(granted)
				}
			}
			ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
			val flags = if(android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
			manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags))
			return true
		}

		/** True while any instance has the controller claimed. */
		@Volatile private var claimed = false

		/**
		 * Gives the controller back to Android if a crash kept [stop] from doing so. Nothing else would
		 * bring the gamepad back until it is plugged in again.
		 */
		fun recover(context: Context)
		{
			Thread {
				val device = findDevice(context) ?: return@Thread
				val seen = InputDevice.getDeviceIds().any { id -> InputDevice.getDevice(id)?.let { it.vendorId == device.vendorId && it.productId == device.productId } == true }
				if(claimed || seen || usbManager(context)?.hasPermission(device) != true)
					return@Thread
				val iface = hidInterface(device) ?: return@Thread
				val connection = usbManager(context)?.openDevice(device) ?: return@Thread
				if(connection.claimInterface(iface, true))
				{
					connection.releaseInterface(iface) // reattaches the kernel driver
					Log.w(TAG, "gave a leftover controller back to Android")
				}
				connection.close()
			}.start()
		}

		private fun setAttachActivityEnabled(context: Context, enabled: Boolean) =
			context.packageManager.setComponentEnabledSetting(ComponentName(context, UsbAttachActivity::class.java),
				if(enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
				PackageManager.DONT_KILL_APP)
	}

	private class Link(val connection: UsbDeviceConnection, val iface: UsbInterface, val input: UsbEndpoint, val output: UsbEndpoint,
		val calibration: DualSenseCalibration, val rumbleV2: Boolean)
	{
		@Volatile var closing = false
		lateinit var reader: Thread
	}

	private val main = Handler(Looper.getMainLooper())
	private val io = Executors.newSingleThreadExecutor { Thread(it, TAG).apply { isDaemon = true } }
	@Volatile private var started = false
	@Volatile private var link: Link? = null // written on the io thread only
	/** True while this class owns the controller. Main thread only. */
	var active = false
		private set

	private var left = DualSenseReport.EFFECT_OFF
	private var right = DualSenseReport.EFFECT_OFF
	private var reduction: Int? = 0
	private var rumbleLeft = 0
	private var rumbleRight = 0
	private val outputQueued = AtomicReference<Link?>()
	private var lastWritten: ByteArray? = null // io thread only

	private val attachReceiver = object: BroadcastReceiver() {
		override fun onReceive(c: Context, intent: Intent) = tryOpen(ATTACH_RETRIES)
	}

	fun start()
	{
		if(started)
			return
		started = true
		ContextCompat.registerReceiver(context, attachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED), ContextCompat.RECEIVER_NOT_EXPORTED)
		tryOpen(0)
	}

	fun stop()
	{
		if(!started)
			return
		started = false
		context.unregisterReceiver(attachReceiver)
		main.removeCallbacksAndMessages(null)
		synchronized(this) {
			left = DualSenseReport.EFFECT_OFF
			right = DualSenseReport.EFFECT_OFF
			reduction = 0
			rumbleLeft = 0
			rumbleRight = 0
		}
		setActive(false)
		io.execute { link?.let { close(it) } }
	}

	private fun setActive(value: Boolean)
	{
		if(active == value)
			return
		active = value
		listener.onUsbControllerActive(value)
	}

	private fun tryOpen(retries: Int)
	{
		io.execute {
			if(!started || link != null)
				return@execute
			val device = findDevice(context)
			if(device != null && usbManager(context)?.hasPermission(device) == true)
				open(device)
			else if(retries > 0)
				main.postDelayed({ tryOpen(retries - 1) }, ATTACH_RETRY_MS)
		}
	}

	private fun open(device: UsbDevice)
	{
		val iface = hidInterface(device) ?: return
		val connection = usbManager(context)?.openDevice(device) ?: return
		if(!connection.claimInterface(iface, true))
		{
			Log.w(TAG, "claiming the controller failed")
			connection.close()
			return
		}
		val calibration = DualSenseCalibration.parse(featureReport(connection, iface, DualSenseCalibration.REPORT_ID, DualSenseCalibration.REPORT_SIZE))
		val rumbleV2 = DualSenseReport.usesRumbleV2(featureReport(connection, iface, DualSenseReport.FIRMWARE_REPORT_ID, DualSenseReport.FIRMWARE_REPORT_SIZE))
		val l = Link(connection, iface, endpoint(iface, UsbConstants.USB_DIR_IN)!!, endpoint(iface, UsbConstants.USB_DIR_OUT)!!, calibration, rumbleV2)
		link = l
		claimed = true
		lastWritten = null
		l.reader = Thread({ read(l) }, "$TAG-read").apply { priority = Thread.MAX_PRIORITY }
		main.post { if(started && link === l) setActive(true) }
		l.reader.start()
		submit()
		Log.w(TAG, "controller claimed, calibrated=${calibration !== DualSenseCalibration.NOMINAL}, rumbleV2=$rumbleV2")
	}

	private fun featureReport(connection: UsbDeviceConnection, iface: UsbInterface, id: Int, size: Int): ByteArray
	{
		val buf = ByteArray(size)
		val n = connection.controlTransfer(0xa1, 0x01, 0x0300 or id, iface.id, buf, size, 500) // GET_REPORT, feature
		return if(n > 0) buf.copyOf(n) else ByteArray(0)
	}

	private fun read(l: Link)
	{
		var buf = ByteArray(DualSenseReport.INPUT_SIZE)
		var last = ByteArray(DualSenseReport.INPUT_SIZE)
		var lastPostNs = 0L
		var failed = 0
		val pending = AtomicReference<DualSenseInput?>()
		while(!l.closing)
		{
			val n = l.connection.bulkTransfer(l.input, buf, buf.size, READ_TIMEOUT_MS)
			if(n <= 0)
			{
				// The controller reports continuously, so silence means it was unplugged or powered off
				if(++failed < MAX_FAILED_READS)
					continue
				if(!l.closing)
				{
					Log.w(TAG, "controller gone")
					main.post { if(link === l || link == null) setActive(false) }
					io.execute { close(l) }
				}
				return
			}
			failed = 0
			val now = SystemClock.elapsedRealtimeNanos()
			if(n < 41 || (!DualSenseReport.controlsChanged(buf, last) && now - lastPostNs < MOTION_INTERVAL_NS))
				continue
			val input = DualSenseReport.parseInput(buf, n, l.calibration, now) ?: continue
			lastPostNs = now
			val swap = last
			last = buf
			buf = swap
			// Only the newest state matters if the main thread is behind
			if(pending.getAndSet(input) == null)
				main.post {
					val newest = pending.getAndSet(null)
					if(newest != null && active && link === l)
						listener.onUsbControllerInput(newest)
				}
		}
	}

	private fun close(l: Link)
	{
		if(link !== l)
			return
		l.closing = true
		l.reader.join() // nothing may use the connection once it is closed
		// Otherwise the last effect would stay on
		val off = DualSenseReport.buildOutput(DualSenseReport.EFFECT_OFF, DualSenseReport.EFFECT_OFF, 0, 0, 0, l.rumbleV2)
		l.connection.bulkTransfer(l.output, off, off.size, 100)
		l.connection.releaseInterface(l.iface) // also reattaches the kernel driver
		l.connection.close()
		link = null
		claimed = false
		Log.w(TAG, "controller released")
	}

	@Synchronized fun setEffects(left: ByteArray, right: ByteArray)
	{
		this.left = left
		this.right = right
		submit()
	}

	@Synchronized fun setIntensity(intensity: Int)
	{
		reduction = DualSenseReport.powerReduction(intensity)
		submit()
	}

	private val rumbleOff = Runnable { setRumble(0, 0) }

	/** Main thread only. Plays until [durationMs] is over or the next call. */
	fun rumble(left: Int, right: Int, durationMs: Int)
	{
		main.removeCallbacks(rumbleOff)
		setRumble(left, right)
		if(left != 0 || right != 0)
			main.postDelayed(rumbleOff, durationMs.toLong())
	}

	@Synchronized private fun setRumble(left: Int, right: Int)
	{
		rumbleLeft = left
		rumbleRight = right
		submit()
	}

	private fun submit()
	{
		val l = link ?: return
		if(outputQueued.getAndSet(l) !== l)
			io.execute {
				outputQueued.set(null)
				if(link === l)
					write(l)
			}
	}

	private fun write(l: Link)
	{
		val report = synchronized(this) {
			val r = reduction
			DualSenseReport.buildOutput(if(r == null) DualSenseReport.EFFECT_OFF else left, if(r == null) DualSenseReport.EFFECT_OFF else right,
				r ?: 0, rumbleLeft, rumbleRight, l.rumbleV2)
		}
		if(lastWritten.contentEquals(report))
			return
		if(l.connection.bulkTransfer(l.output, report, report.size, 100) == report.size)
			lastWritten = report
		else
			Log.w(TAG, "output report failed")
	}
}

// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Plays the console's adaptive trigger effects on a built-in DualSense.
 *
 * Android has no trigger effect API, but the PlayStation Portal's kernel exposes its own controller's
 * raw HID node as /dev/dualsense. Everywhere else the node is missing (or SELinux denies it) and this
 * class does nothing.
 *
 * The node is opened for each write and closed again: the Portal's hidraw driver touches the HID device
 * in close(), so an fd held while the controller powers off (screen off) would be a use after free.
 */
class DualSenseTriggers
{
	companion object
	{
		private const val TAG = "DualSenseTriggers"
		private const val NODE = "/dev/dualsense"
		const val EFFECT_SIZE = 11
		private const val REPORT_SIZE = 48
		/** Trigger motor power reduction (high nibble) per console intensity setting; null = triggers off. */
		fun powerReduction(intensity: Int): Int? = when(intensity)
		{
			0 -> null
			2 -> 0x60 // medium
			3 -> 0x90 // weak
			else -> 0x00 // strong
		}

		/** DualSense USB output report. [left]/[right] are the effect type followed by its 10 parameters. */
		fun buildReport(left: ByteArray, right: ByteArray, powerReduction: Int): ByteArray
		{
			require(left.size == EFFECT_SIZE && right.size == EFFECT_SIZE)
			val report = ByteArray(REPORT_SIZE)
			report[0] = 0x02
			report[1] = 0x0c // right + left trigger effect valid
			report[2] = 0x40 // motor power reduction valid
			right.copyInto(report, 11)
			left.copyInto(report, 22)
			report[37] = powerReduction.toByte()
			return report
		}

		private val effectOff = ByteArray(EFFECT_SIZE).also { it[0] = 0x05 }
		private val writer = Executors.newSingleThreadExecutor { Thread(it, TAG).apply { isDaemon = true } }
	}

	private var left = effectOff
	private var right = effectOff
	private var reduction: Int? = 0
	private val pending = AtomicReference<ByteArray?>()
	// Only touched on the writer thread
	private var lastWritten: ByteArray? = null
	private var unavailable = false

	@Synchronized fun setEffects(left: ByteArray, right: ByteArray)
	{
		this.left = left
		this.right = right
		submit()
	}

	@Synchronized fun setIntensity(intensity: Int)
	{
		reduction = powerReduction(intensity)
		submit()
	}

	/** Releases both triggers. Call when the stream ends, otherwise the last effect stays on. */
	@Synchronized fun reset()
	{
		left = effectOff
		right = effectOff
		reduction = 0
		submit()
		writer.execute {
			lastWritten = null
			unavailable = false
		}
	}

	private fun submit()
	{
		val r = reduction
		val report = if(r == null) buildReport(effectOff, effectOff, 0) else buildReport(left, right, r)
		// Only the newest state matters: a write already queued picks this one up
		if(pending.getAndSet(report) == null)
			writer.execute { pending.getAndSet(null)?.let { write(it) } }
	}

	private fun write(report: ByteArray)
	{
		if(unavailable || lastWritten.contentEquals(report))
			return
		// Nothing was played yet, so there is nothing to release
		if(lastWritten == null && report[11] == effectOff[0] && report[22] == effectOff[0])
			return
		try
		{
			val fd = Os.open(NODE, OsConstants.O_WRONLY, 0)
			try { Os.write(fd, report, 0, report.size) } finally { Os.close(fd) }
			if(lastWritten == null)
				Log.i(TAG, "adaptive triggers active")
			lastWritten = report
		}
		catch(e: ErrnoException)
		{
			Log.i(TAG, "adaptive triggers unavailable: ${e.message}")
			unavailable = true
		}
		catch(e: java.io.IOException)
		{
			Log.w(TAG, "trigger write failed", e)
			unavailable = true
		}
	}
}

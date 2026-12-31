// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import com.metallic.chiaki.lib.ControllerState
import kotlin.math.abs

/** One finger on the DualSense touchpad, scaled to [ControllerState]'s touchpad size. */
data class DualSenseTouch(val id: Int, val x: UShort, val y: UShort)

/** Decoded DualSense USB input report. Dpad buttons are included in [buttons]. */
class DualSenseInput(
	val buttons: UInt,
	val leftX: Short, val leftY: Short, val rightX: Short, val rightY: Short,
	val l2: UByte, val r2: UByte,
	val touches: List<DualSenseTouch>,
	/** rad/s and G in the controller's frame, same axes as Android's controller sensors */
	val gyro: FloatArray, val accel: FloatArray,
	val timestampNs: Long)

/** Per-axis scale and offset for the motion sensors, read from the controller. */
class DualSenseCalibration private constructor(
	private val gyroScale: FloatArray, private val accelScale: FloatArray, private val accelBias: FloatArray)
{
	fun gyro(axis: Int, raw: Int) = raw * gyroScale[axis]
	fun accel(axis: Int, raw: Int) = (raw - accelBias[axis]) * accelScale[axis]

	companion object
	{
		const val REPORT_ID = 0x05
		const val REPORT_SIZE = 41
		private const val DEG_TO_RAD = (Math.PI / 180.0).toFloat()

		/** Nominal sensitivity, for controllers that don't return usable calibration data. */
		val NOMINAL = DualSenseCalibration(FloatArray(3) { 2000f / 32768f * DEG_TO_RAD }, FloatArray(3) { 1f / 8192f }, FloatArray(3))

		/** Feature report 0x05, same formulas as the kernel's hid-playstation. */
		fun parse(r: ByteArray): DualSenseCalibration
		{
			if(r.size < 35 || r[0].toInt() != REPORT_ID)
				return NOMINAL
			val speed2x = (s16(r, 19) + s16(r, 21)).toFloat()
			val gyro = FloatArray(3) {
				val bias = s16(r, 1 + it * 2)
				val denom = abs(s16(r, 7 + it * 4) - bias) + abs(s16(r, 9 + it * 4) - bias)
				if(denom == 0 || speed2x <= 0f) return NOMINAL
				speed2x / denom * DEG_TO_RAD
			}
			val bias = FloatArray(3)
			val accel = FloatArray(3) {
				val plus = s16(r, 23 + it * 4)
				val range2g = plus - s16(r, 25 + it * 4)
				if(range2g <= 0) return NOMINAL
				bias[it] = plus - range2g / 2f
				2f / range2g
			}
			return DualSenseCalibration(gyro, accel, bias)
		}
	}
}

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff
private fun s16(b: ByteArray, i: Int) = (u8(b, i) or (b[i + 1].toInt() shl 8)).toShort().toInt()

object DualSenseReport
{
	const val INPUT_ID = 0x01
	const val INPUT_SIZE = 64
	const val OUTPUT_ID = 0x02
	const val OUTPUT_SIZE = 48
	const val EFFECT_SIZE = 11
	private const val TOUCHPAD_RAW_WIDTH = 1920
	private const val TOUCHPAD_RAW_HEIGHT = 1080
	val EFFECT_OFF: ByteArray get() = ByteArray(EFFECT_SIZE).also { it[0] = 0x05 }

	fun parseInput(r: ByteArray, size: Int, calibration: DualSenseCalibration, timestampNs: Long): DualSenseInput?
	{
		if(size < 41 || r[0].toInt() != INPUT_ID)
			return null
		var buttons = when(u8(r, 8) and 0x0f)
		{
			0 -> ControllerState.BUTTON_DPAD_UP
			1 -> ControllerState.BUTTON_DPAD_UP or ControllerState.BUTTON_DPAD_RIGHT
			2 -> ControllerState.BUTTON_DPAD_RIGHT
			3 -> ControllerState.BUTTON_DPAD_RIGHT or ControllerState.BUTTON_DPAD_DOWN
			4 -> ControllerState.BUTTON_DPAD_DOWN
			5 -> ControllerState.BUTTON_DPAD_DOWN or ControllerState.BUTTON_DPAD_LEFT
			6 -> ControllerState.BUTTON_DPAD_LEFT
			7 -> ControllerState.BUTTON_DPAD_LEFT or ControllerState.BUTTON_DPAD_UP
			else -> 0U
		}
		fun button(byte: Int, mask: Int, button: UInt) { if(u8(r, byte) and mask != 0) buttons = buttons or button }
		button(8, 0x10, ControllerState.BUTTON_BOX)
		button(8, 0x20, ControllerState.BUTTON_CROSS)
		button(8, 0x40, ControllerState.BUTTON_MOON)
		button(8, 0x80, ControllerState.BUTTON_PYRAMID)
		button(9, 0x01, ControllerState.BUTTON_L1)
		button(9, 0x02, ControllerState.BUTTON_R1)
		button(9, 0x10, ControllerState.BUTTON_SHARE)
		button(9, 0x20, ControllerState.BUTTON_OPTIONS)
		button(9, 0x40, ControllerState.BUTTON_L3)
		button(9, 0x80, ControllerState.BUTTON_R3)
		button(10, 0x01, ControllerState.BUTTON_PS)
		button(10, 0x02, ControllerState.BUTTON_TOUCHPAD)

		fun stick(i: Int) = ((u8(r, i) * 2 - 255) * Short.MAX_VALUE.toInt() / 255).toShort()
		val touches = (0..1).mapNotNull {
			val o = 33 + it * 4
			if(u8(r, o) and 0x80 != 0) // not touching
				return@mapNotNull null
			val x = u8(r, o + 1) or ((u8(r, o + 2) and 0x0f) shl 8)
			val y = (u8(r, o + 2) shr 4) or (u8(r, o + 3) shl 4)
			DualSenseTouch(u8(r, o), scale(x, TOUCHPAD_RAW_WIDTH, ControllerState.TOUCHPAD_WIDTH), scale(y, TOUCHPAD_RAW_HEIGHT, ControllerState.TOUCHPAD_HEIGHT))
		}
		return DualSenseInput(buttons, stick(1), stick(2), stick(3), stick(4), u8(r, 5).toUByte(), u8(r, 6).toUByte(), touches,
			FloatArray(3) { calibration.gyro(it, s16(r, 16 + it * 2)) },
			FloatArray(3) { calibration.accel(it, s16(r, 22 + it * 2)) },
			timestampNs)
	}

	private fun scale(v: Int, from: Int, to: UShort) = (v.coerceAtMost(from - 1) * (to.toInt() - 1) / (from - 1)).toUShort()

	/** True if buttons, sticks, triggers or touches differ; ignores the counter and motion data. */
	fun controlsChanged(a: ByteArray, b: ByteArray): Boolean
	{
		for(i in 1..10)
			if(i != 7 && a[i] != b[i])
				return true
		for(i in 33..40)
			if(a[i] != b[i])
				return true
		return false
	}

	/** Trigger motor power reduction per console intensity setting; null = triggers off. */
	fun powerReduction(intensity: Int): Int? = when(intensity)
	{
		0 -> null
		2 -> 0x60 // medium
		3 -> 0x90 // weak
		else -> 0x00 // strong
	}

	/**
	 * Output report with both trigger effects (type followed by 10 parameters) and both rumble motors.
	 * Everything else (LEDs, audio, mute) is left as it is. [rumbleV2] is for firmware 2.21 and newer.
	 */
	fun buildOutput(left: ByteArray, right: ByteArray, powerReduction: Int, rumbleLeft: Int, rumbleRight: Int, rumbleV2: Boolean): ByteArray
	{
		require(left.size == EFFECT_SIZE && right.size == EFFECT_SIZE)
		val report = ByteArray(OUTPUT_SIZE)
		report[0] = OUTPUT_ID.toByte()
		report[1] = (0x04 or 0x08 or 0x02 or (if(rumbleV2) 0 else 0x01)).toByte() // right + left trigger, rumble
		report[2] = 0x40 // motor power reduction valid
		report[3] = rumbleRight.toByte()
		report[4] = rumbleLeft.toByte()
		right.copyInto(report, 11)
		left.copyInto(report, 22)
		report[37] = powerReduction.toByte()
		if(rumbleV2)
			report[39] = 0x04
		return report
	}

	const val FIRMWARE_REPORT_ID = 0x20
	const val FIRMWARE_REPORT_SIZE = 64
	fun usesRumbleV2(firmware: ByteArray) =
		firmware.size >= 46 && firmware[0].toInt() == FIRMWARE_REPORT_ID && (s16(firmware, 44) and 0xffff) >= 0x0215
}

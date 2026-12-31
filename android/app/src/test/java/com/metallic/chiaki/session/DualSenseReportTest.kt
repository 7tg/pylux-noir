// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import com.metallic.chiaki.lib.ControllerState
import org.junit.Assert.*
import org.junit.Test

class DualSenseReportTest
{
	private fun idle() = ByteArray(64).also {
		it[0] = 0x01
		for(i in 1..4) it[i] = 0x80.toByte()
		it[8] = 0x08 // dpad released
		it[33] = 0x80.toByte()
		it[37] = 0x80.toByte()
	}

	private fun ByteArray.put16(i: Int, v: Int) { this[i] = v.toByte(); this[i + 1] = (v shr 8).toByte() }
	private fun parse(r: ByteArray, c: DualSenseCalibration = DualSenseCalibration.NOMINAL) = DualSenseReport.parseInput(r, r.size, c, 0L)!!

	@Test
	fun idleReport()
	{
		val s = parse(idle())
		assertEquals(0U, s.buttons)
		assertEquals(0, s.leftX / 256)
		assertTrue(s.touches.isEmpty())
	}

	@Test
	fun buttons()
	{
		fun with(byte: Int, value: Int) = parse(idle().also { it[byte] = value.toByte() }).buttons
		assertEquals(ControllerState.BUTTON_BOX, with(8, 0x18))
		assertEquals(ControllerState.BUTTON_CROSS, with(8, 0x28))
		assertEquals(ControllerState.BUTTON_MOON, with(8, 0x48))
		assertEquals(ControllerState.BUTTON_PYRAMID, with(8, 0x88))
		assertEquals(ControllerState.BUTTON_DPAD_UP, with(8, 0))
		assertEquals(ControllerState.BUTTON_DPAD_DOWN or ControllerState.BUTTON_DPAD_LEFT, with(8, 5))
		assertEquals(ControllerState.BUTTON_L1 or ControllerState.BUTTON_R3, with(9, 0x81))
		assertEquals(ControllerState.BUTTON_SHARE or ControllerState.BUTTON_OPTIONS, with(9, 0x30))
		assertEquals(0U, with(9, 0x0c)) // L2/R2 are sent as analog values
		assertEquals(ControllerState.BUTTON_PS or ControllerState.BUTTON_TOUCHPAD, with(10, 0x07)) // 4 = mute
	}

	@Test
	fun sticksAndTriggers()
	{
		val s = parse(idle().also { it[1] = 0; it[2] = 0xff.toByte(); it[5] = 0xff.toByte(); it[6] = 0x40 })
		assertEquals((-32767).toShort(), s.leftX)
		assertEquals(Short.MAX_VALUE, s.leftY)
		assertEquals(255.toUByte(), s.l2)
		assertEquals(0x40.toUByte(), s.r2)
	}

	@Test
	fun touchpad()
	{
		// second finger, id 5, x 1919 (0x77f), y 1079 (0x437)
		val s = parse(idle().also { it[37] = 5; it[38] = 0x7f; it[39] = 0x77; it[40] = 0x43 })
		assertEquals(listOf(DualSenseTouch(5, 1919.toUShort(), 941.toUShort())), s.touches)
	}

	@Test
	fun motionUsesCalibration()
	{
		val c = ByteArray(41).also {
			it[0] = 0x05
			for(axis in 0..2)
			{
				it.put16(7 + axis * 4, 8000)
				it.put16(9 + axis * 4, -8000)
				it.put16(23 + axis * 4, 8292)
				it.put16(25 + axis * 4, -8092)
			}
			it.put16(19, 500)
			it.put16(21, 500)
		}
		val s = parse(idle().also { it.put16(16, 8000); it.put16(24, 8292) }, DualSenseCalibration.parse(c))
		assertEquals(Math.toRadians(500.0).toFloat(), s.gyro[0], 0.001f)
		assertEquals(1f, s.accel[1], 0.001f)
	}

	@Test
	fun unusableCalibrationFallsBack()
	{
		assertSame(DualSenseCalibration.NOMINAL, DualSenseCalibration.parse(ByteArray(0)))
		assertSame(DualSenseCalibration.NOMINAL, DualSenseCalibration.parse(ByteArray(41).also { it[0] = 0x05 }))
	}

	@Test
	fun motionAndCounterAreNotControlChanges()
	{
		assertFalse(DualSenseReport.controlsChanged(idle(), idle().also { it[7] = 9; it[16] = 50; it[28] = 3 }))
		assertTrue(DualSenseReport.controlsChanged(idle(), idle().also { it[9] = 1 }))
		assertTrue(DualSenseReport.controlsChanged(idle(), idle().also { it[34] = 1 }))
	}

	@Test
	fun rejectsOtherReports()
	{
		assertNull(DualSenseReport.parseInput(idle().also { it[0] = 0x31 }, 64, DualSenseCalibration.NOMINAL, 0L))
		assertNull(DualSenseReport.parseInput(idle(), 10, DualSenseCalibration.NOMINAL, 0L))
	}

	@Test
	fun outputLayout()
	{
		val left = ByteArray(11) { (0x10 + it).toByte() }
		val right = ByteArray(11) { (0x30 + it).toByte() }
		val r = DualSenseReport.buildOutput(left, right, 0x60, 200, 100, rumbleV2 = true)
		assertEquals(48, r.size)
		assertArrayEquals(byteArrayOf(0x02, 0x0e, 0x40, 100, 200.toByte()), r.copyOfRange(0, 5))
		assertArrayEquals(ByteArray(6), r.copyOfRange(5, 11))
		assertArrayEquals(right, r.copyOfRange(11, 22))
		assertArrayEquals(left, r.copyOfRange(22, 33))
		assertEquals(0x60, r[37].toInt())
		assertEquals(0x04, r[39].toInt())
		assertArrayEquals(ByteArray(8), r.copyOfRange(40, 48)) // LEDs untouched
		assertEquals(0x0f, DualSenseReport.buildOutput(left, right, 0, 0, 0, rumbleV2 = false)[1].toInt())
	}

	@Test
	fun consoleIntensityMapsToPowerReduction()
	{
		assertNull(DualSenseReport.powerReduction(0))
		assertEquals(0x00, DualSenseReport.powerReduction(1))
		assertEquals(0x60, DualSenseReport.powerReduction(2))
		assertEquals(0x90, DualSenseReport.powerReduction(3))
	}
}

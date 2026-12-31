// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DualSenseTriggersTest
{
	@Test
	fun reportLayoutMatchesDualSenseUsbOutput()
	{
		val left = ByteArray(11) { (0x10 + it).toByte() }
		val right = ByteArray(11) { (0x30 + it).toByte() }
		val report = DualSenseTriggers.buildReport(left, right, 0x60)
		assertEquals(48, report.size)
		assertArrayEquals(byteArrayOf(0x02, 0x0c, 0x40), report.copyOfRange(0, 3))
		assertArrayEquals(ByteArray(8), report.copyOfRange(3, 11)) // rumble, audio and mute untouched
		assertArrayEquals(right, report.copyOfRange(11, 22))
		assertArrayEquals(left, report.copyOfRange(22, 33))
		assertEquals(0x60, report[37].toInt())
		assertArrayEquals(ByteArray(10), report.copyOfRange(38, 48)) // LEDs untouched
	}

	@Test
	fun consoleIntensityMapsToPowerReduction()
	{
		assertNull(DualSenseTriggers.powerReduction(0))
		assertEquals(0x00, DualSenseTriggers.powerReduction(1))
		assertEquals(0x60, DualSenseTriggers.powerReduction(2))
		assertEquals(0x90, DualSenseTriggers.powerReduction(3))
	}
}

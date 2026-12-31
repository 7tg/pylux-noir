// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import com.metallic.chiaki.common.*
import com.metallic.chiaki.lib.DiscoveryHost
import com.metallic.chiaki.lib.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class PortalHostsTest
{
	private fun registered(id: Long) = RegisteredHost(id = id, target = Target.PS5_1, apSsid = null, apBssid = null, apKey = null, apName = null,
		serverMac = MacAddress(id), serverNickname = "PS5-$id", rpRegistKey = ByteArray(16), rpKeyType = 0, rpKey = ByteArray(16))
	private fun found(host: RegisteredHost?, address: String) = DiscoveredDisplayHost(host,
		DiscoveryHost(DiscoveryHost.State.READY, 0U, address, null, null, null, null, null, null, null))
	private fun manual(host: RegisteredHost?, address: String) = ManualDisplayHost(host, ManualHost(host = address, registeredHost = host?.id))

	@Test
	fun manualEntryIsHiddenWhileTheConsoleIsFound()
	{
		val console = registered(1)
		val discovered = found(console, "192.168.1.5")
		val manual = manual(console, "192.168.1.5")
		assertEquals(listOf(discovered), portalHosts(listOf(discovered, manual)))
		assertEquals(listOf(manual), portalHosts(listOf(manual)))
		assertSame(manual, manualEntry(discovered, listOf(discovered, manual)))
	}

	@Test
	fun pairedConsolesComeFirstAndOthersStay()
	{
		val unpaired = found(null, "192.168.1.9")
		val a = manual(registered(1), "a")
		val b = found(registered(2), "b")
		assertEquals(listOf(a, b, unpaired), portalHosts(listOf(unpaired, a, b)))
		assertNull(manualEntry(unpaired, listOf(unpaired, a, b)))
	}
}

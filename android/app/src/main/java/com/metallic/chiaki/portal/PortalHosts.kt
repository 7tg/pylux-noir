// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.portal

import com.metallic.chiaki.common.DiscoveredDisplayHost
import com.metallic.chiaki.common.DisplayHost
import com.metallic.chiaki.common.ManualDisplayHost

/**
 * The consoles to page through: one entry per console, paired ones first. A manual entry (used away
 * from home) is left out while the same console is found on the network.
 */
fun portalHosts(hosts: List<DisplayHost>): List<DisplayHost>
{
	val found = hosts.filterIsInstance<DiscoveredDisplayHost>().mapNotNull { it.registeredHost?.id }.toSet()
	return hosts.filterNot { it is ManualDisplayHost && it.registeredHost?.id in found }
		.sortedBy { !it.isRegistered }
}

/** The manual entry behind [host], so it can be edited while the discovered one is shown. */
fun manualEntry(host: DisplayHost, hosts: List<DisplayHost>): ManualDisplayHost? =
	host as? ManualDisplayHost ?: hosts.filterIsInstance<ManualDisplayHost>().find { host.registeredHost != null && it.registeredHost?.id == host.registeredHost?.id }

/** Identifies a console across list updates. */
val DisplayHost.portalKey: String get() = registeredHost?.id?.toString() ?: id ?: host

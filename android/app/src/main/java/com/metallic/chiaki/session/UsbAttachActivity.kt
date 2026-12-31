// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.session

import android.app.Activity
import android.os.Bundle

/**
 * Does nothing. Android only remembers a USB permission for apps with an activity that handles the
 * device being attached, and starts it each time, so this one closes right away.
 */
class UsbAttachActivity: Activity()
{
	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		finish()
	}
}

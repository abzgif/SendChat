package com.bytegif.sendchat.viewmodel

import platform.Foundation.NSBundle

actual object AppVersion {
    actual val current: String =
        (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_APP_VERSION
}

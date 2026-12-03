package com.bytegif.sendchat.platform

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.UIKit.UIPasteboard

actual class ClipboardManager actual constructor() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var monitorJob: Job? = null
    private var lastKnownText: String? = null
    private var lastChangeCount: Long = -1L

    actual fun getText(): String? {
        return UIPasteboard.generalPasteboard.string
    }

    actual fun setText(text: String) {
        lastKnownText = text
        UIPasteboard.generalPasteboard.string = text
        lastChangeCount = UIPasteboard.generalPasteboard.changeCount
    }

    actual fun startObserving(onClipboardChanged: (String) -> Unit) {
        stopObserving()
        lastChangeCount = UIPasteboard.generalPasteboard.changeCount
        lastKnownText = getText()

        monitorJob = scope.launch {
            while (isActive) {
                delay(1500)
                val currentCount = UIPasteboard.generalPasteboard.changeCount
                if (currentCount != lastChangeCount) {
                    lastChangeCount = currentCount
                    val current = getText()
                    if (!current.isNullOrBlank() && current != lastKnownText) {
                        lastKnownText = current
                        onClipboardChanged(current)
                    }
                }
            }
        }
    }

    actual fun stopObserving() {
        monitorJob?.cancel()
        monitorJob = null
    }
}

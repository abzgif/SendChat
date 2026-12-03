package com.bytegif.sendchat.platform

import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNTimeIntervalNotificationTrigger
import platform.UserNotifications.UNUserNotificationCenter

actual object Notifier {
    actual fun showNotification(title: String, body: String, deviceId: String?, isMuted: Boolean) {
        runCatching {
            val content = UNMutableNotificationContent().apply {
                setTitle(title)
                setBody(body)
                if (!isMuted) {
                    setSound(UNNotificationSound.defaultSound)
                }
            }
            val trigger = UNTimeIntervalNotificationTrigger.triggerWithTimeInterval(0.1, repeats = false)
            val request = UNNotificationRequest.requestWithIdentifier(
                identifier = randomUuid(),
                content = content,
                trigger = trigger
            )
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(request, withCompletionHandler = null)
        }
    }
}

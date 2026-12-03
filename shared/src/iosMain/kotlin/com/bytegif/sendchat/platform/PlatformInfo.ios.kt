package com.bytegif.sendchat.platform

import com.bytegif.sendchat.data.file.FileManager
import com.bytegif.sendchat.domain.model.DevicePlatform
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.CPointerVar
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIViewController
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.IFF_LOOPBACK
import platform.posix.IFF_UP
import platform.posix.INET_ADDRSTRLEN
import platform.posix.sockaddr_in

@OptIn(ExperimentalForeignApi::class)
actual object PlatformInfo {
    actual val platform: DevicePlatform = DevicePlatform.IOS

    private const val DEVICE_ID_KEY = "sendchat_device_id"

    actual fun getDefaultDeviceName(): String {
        return UIDevice.currentDevice.name.ifBlank { "iPhone" }
    }

    actual fun getDefaultDownloadDirectory(): String {
        val paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        val docsDir = (paths.firstOrNull() as? String) ?: FileManager.getTempDirectory()
        val downloadDir = "${docsDir.trimEnd('/')}/SendChat"
        FileManager.createDirectories(downloadDir)
        return downloadDir
    }

    actual fun generateDeviceId(): String {
        val defaults = NSUserDefaults.standardUserDefaults
        val existing = defaults.stringForKey(DEVICE_ID_KEY)
        if (!existing.isNullOrBlank()) return existing
        val created = randomUuid()
        defaults.setObject(created, forKey = DEVICE_ID_KEY)
        return created
    }

    actual fun openFileInDefaultApp(filePath: String) {
        val rootVc = topViewController() ?: return
        val url = NSURL.fileURLWithPath(filePath)
        val activityVc = UIActivityViewController(activityItems = listOf(url), applicationActivities = null)
        rootVc.presentViewController(activityVc, animated = true, completion = null)
    }

    actual fun openDirectoryInFileManager(directoryPath: String) {
        val encoded = directoryPath.replace(" ", "%20")
        val url = NSURL.URLWithString("shareddocuments://$encoded") ?: return
        if (UIApplication.sharedApplication.canOpenURL(url)) {
            UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
        }
    }

    actual fun getLocalIpAddresses(): List<String> {
        val ips = mutableListOf<String>()
        memScoped {
            val ifaddrsPtr = alloc<CPointerVar<ifaddrs>>()
            if (getifaddrs(ifaddrsPtr.ptr) == 0) {
                try {
                    var current = ifaddrsPtr.value
                    while (current != null) {
                        val ifa = current.pointed
                        val flags = ifa.ifa_flags.toInt()
                        val addr = ifa.ifa_addr
                        if ((flags and IFF_UP) != 0 && (flags and IFF_LOOPBACK) == 0 && addr != null) {
                            if (addr.pointed.sa_family.toInt() == AF_INET) {
                                val sin = addr.reinterpret<sockaddr_in>()
                                val buf = allocArray<ByteVar>(INET_ADDRSTRLEN)
                                val res = inet_ntop(AF_INET, sin.pointed.sin_addr.ptr, buf, INET_ADDRSTRLEN.convert())
                                if (res != null) {
                                    val ipStr = buf.toKString()
                                    if (ipStr.isNotBlank() && ipStr != "127.0.0.1") {
                                        ips.add(ipStr)
                                    }
                                }
                            }
                        }
                        current = ifa.ifa_next
                    }
                } finally {
                    freeifaddrs(ifaddrsPtr.value)
                }
            }
        }
        return ips.distinct()
    }

    actual fun scanMediaFile(filePath: String) {
        // Files are saved directly in the app's Documents/SendChat directory (exposed in Files app)
    }

    private fun topViewController(): UIViewController? {
        var vc = UIApplication.sharedApplication.keyWindow?.rootViewController ?: return null
        while (vc.presentedViewController != null) {
            vc = vc.presentedViewController!!
        }
        return vc
    }
}

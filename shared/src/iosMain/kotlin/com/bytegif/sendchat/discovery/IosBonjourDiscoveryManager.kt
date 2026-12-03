package com.bytegif.sendchat.discovery

import com.bytegif.sendchat.domain.model.Device
import com.bytegif.sendchat.domain.model.DevicePlatform
import com.bytegif.sendchat.platform.currentTimeMillis
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.addressOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSRunLoop
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.INET_ADDRSTRLEN
import platform.posix.sockaddr
import platform.posix.sockaddr_in

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosBonjourDiscoveryManager : DiscoveryManager {
    private val _discoveredDevices = MutableStateFlow<List<Device>>(emptyList())
    override val discoveredDevices: StateFlow<List<Device>> = _discoveredDevices.asStateFlow()

    private val serviceType = "_sendchat._tcp."
    private val serviceDomain = "local."

    private var localDevice: Device? = null
    private var publishedService: NSNetService? = null
    private var browser: NSNetServiceBrowser? = null
    private val resolvingServices = mutableListOf<NSNetService>()
    private val devicesMap = mutableMapOf<String, Device>()

    private val serviceDelegate = object : NSObject(), NSNetServiceDelegateProtocol {
        override fun netServiceDidResolveAddress(sender: NSNetService) {
            val hostIp = extractIpv4(sender) ?: sender.hostName ?: return
            val txtData = sender.TXTRecordData()
            val txtDict = if (txtData != null) NSNetService.dictionaryFromTXTRecordData(txtData) else emptyMap<Any?, Any?>()

            val deviceId = txtString(txtDict, "id") ?: sender.name
            if (deviceId == localDevice?.id) return

            val deviceName = txtString(txtDict, "name") ?: sender.name
            val platformStr = txtString(txtDict, "platform") ?: "UNKNOWN"
            val fp = txtString(txtDict, "fp") ?: ""
            val port = sender.port.toInt().let { if (it > 0) it else 42831 }

            val device = Device(
                id = deviceId,
                name = deviceName,
                platform = DevicePlatform.fromString(platformStr),
                ip = hostIp,
                port = port,
                publicKeyFingerprint = fp,
                isPaired = false,
                isOnline = true,
                lastSeen = currentTimeMillis()
            )
            devicesMap[device.id] = device
            _discoveredDevices.value = devicesMap.values.toList()
        }
    }

    private val browserDelegate = object : NSObject(), NSNetServiceBrowserDelegateProtocol {
        @ObjCSignatureOverride
        override fun netServiceBrowser(browser: NSNetServiceBrowser, didFindService: NSNetService, moreComing: Boolean) {
            resolvingServices.add(didFindService)
            didFindService.delegate = serviceDelegate
            didFindService.resolveWithTimeout(5.0)
        }

        @ObjCSignatureOverride
        override fun netServiceBrowser(browser: NSNetServiceBrowser, didRemoveService: NSNetService, moreComing: Boolean) {
            resolvingServices.remove(didRemoveService)
            val txtData = didRemoveService.TXTRecordData()
            val txtDict = if (txtData != null) NSNetService.dictionaryFromTXTRecordData(txtData) else emptyMap<Any?, Any?>()
            val id = txtString(txtDict, "id") ?: didRemoveService.name
            devicesMap.remove(id)
            _discoveredDevices.value = devicesMap.values.toList()
        }
    }

    override suspend fun start(localDevice: Device) {
        this.localDevice = localDevice
        dispatch_async(dispatch_get_main_queue()) {
            stopInternal()
            startPublishing(localDevice)
            startBrowsing()
        }
    }

    override suspend fun stop() {
        dispatch_async(dispatch_get_main_queue()) {
            stopInternal()
        }
    }

    override suspend fun refresh() {
        val current = localDevice ?: return
        dispatch_async(dispatch_get_main_queue()) {
            browser?.stop()
            browser = null
            resolvingServices.clear()
            startBrowsing()
            if (publishedService == null) {
                startPublishing(current)
            }
        }
    }

    private fun startPublishing(device: Device) {
        val service = NSNetService(
            domain = serviceDomain,
            type = serviceType,
            name = "${device.name}-${device.id.take(6)}",
            port = device.port
        )
        val txtMap = mapOf<Any?, Any?>(
            "id" to device.id.toUtf8Data(),
            "name" to device.name.toUtf8Data(),
            "platform" to device.platform.name.toUtf8Data(),
            "fp" to device.publicKeyFingerprint.toUtf8Data()
        )
        service.setTXTRecordData(NSNetService.dataFromTXTRecordDictionary(txtMap))
        service.scheduleInRunLoop(NSRunLoop.mainRunLoop(), forMode = "kCFRunLoopDefaultMode")
        service.publish()
        publishedService = service
    }

    private fun startBrowsing() {
        val b = NSNetServiceBrowser()
        b.delegate = browserDelegate
        b.scheduleInRunLoop(NSRunLoop.mainRunLoop(), forMode = "kCFRunLoopDefaultMode")
        b.searchForServicesOfType(serviceType, inDomain = serviceDomain)
        browser = b
    }

    private fun stopInternal() {
        publishedService?.stop()
        publishedService = null
        browser?.stop()
        browser = null
        resolvingServices.clear()
        devicesMap.clear()
        _discoveredDevices.value = emptyList()
    }

    private fun txtString(dict: Map<Any?, *>, key: String): String? {
        val data = dict[key] as? NSData ?: return null
        return NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
    }

    private fun String.toUtf8Data(): NSData {
        val bytes = this.encodeToByteArray()
        return bytes.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert())
        }
    }

    private fun extractIpv4(service: NSNetService): String? {
        val addresses = service.addresses ?: return null
        for (addrObj in addresses) {
            val data = addrObj as? NSData ?: continue
            val bytes = data.bytes ?: continue
            val sa = bytes.reinterpret<sockaddr>()
            if (sa.pointed.sa_family.toInt() == AF_INET) {
                val sin = bytes.reinterpret<sockaddr_in>()
                memScoped {
                    val buf = allocArray<ByteVar>(INET_ADDRSTRLEN)
                    val res = inet_ntop(AF_INET, sin.pointed.sin_addr.ptr, buf, INET_ADDRSTRLEN.convert())
                    if (res != null) {
                        val ip = buf.toKString()
                        if (ip.isNotBlank() && ip != "127.0.0.1") return ip
                    }
                }
            }
        }
        return null
    }
}

actual fun createDiscoveryManager(): DiscoveryManager = IosBonjourDiscoveryManager()

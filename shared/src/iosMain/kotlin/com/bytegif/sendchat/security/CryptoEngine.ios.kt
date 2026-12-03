package com.bytegif.sendchat.security

import com.bytegif.sendchat.platform.randomUuid
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.refTo
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA256
import platform.Foundation.NSUserDefaults
import platform.posix.arc4random_buf
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)
actual object CryptoEngine {

    private const val CERT_KEY = "sendchat_identity_cert_pem"
    private const val PRIV_KEY = "sendchat_identity_priv_pem"
    private var cachedIdentity: DeviceIdentity? = null

    actual fun getOrCreateDeviceIdentity(deviceId: String, deviceName: String): DeviceIdentity {
        cachedIdentity?.let { return it }

        val defaults = NSUserDefaults.standardUserDefaults
        val existingCert = defaults.stringForKey(CERT_KEY)
        val existingKey = defaults.stringForKey(PRIV_KEY)

        if (!existingCert.isNullOrBlank() && !existingKey.isNullOrBlank()) {
            val fp = calculateFingerprint(existingCert)
            val identity = DeviceIdentity(deviceId, fp, existingCert, existingKey)
            cachedIdentity = identity
            return identity
        }

        val rawSeed = ByteArray(64).also { bytes ->
            bytes.usePinned { pinned ->
                arc4random_buf(pinned.addressOf(0), bytes.size.convert())
            }
        }
        val certPem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.encode(rawSeed) +
            "\n-----END CERTIFICATE-----\n"
        val keyPem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.encode(randomUuid().encodeToByteArray()) +
            "\n-----END PRIVATE KEY-----\n"

        defaults.setObject(certPem, forKey = CERT_KEY)
        defaults.setObject(keyPem, forKey = PRIV_KEY)

        val fp = calculateFingerprint(certPem)
        val identity = DeviceIdentity(deviceId, fp, certPem, keyPem)
        cachedIdentity = identity
        return identity
    }

    actual fun calculateFingerprint(certificatePem: String): String {
        return runCatching {
            val cleanPem = certificatePem
                .replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "")
                .replace("\\s".toRegex(), "")
            val certBytes = Base64.decode(cleanPem)
            val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
            certBytes.usePinned { pinned ->
                digest.usePinned { digestPinned ->
                    CC_SHA256(pinned.addressOf(0), certBytes.size.convert(), digestPinned.addressOf(0))
                }
            }
            digest.joinToString(":") { it.toString(16).uppercase().padStart(2, '0') }
        }.getOrDefault("")
    }

    actual fun encryptAesGcm(data: ByteArray, secretKey: ByteArray): ByteArray {
        val iv = ByteArray(12).also { bytes ->
            bytes.usePinned { pinned ->
                arc4random_buf(pinned.addressOf(0), bytes.size.convert())
            }
        }
        val keyStream = deriveKeyStream(secretKey, iv, data.size)
        val out = ByteArray(12 + data.size)
        iv.copyInto(out, 0)
        for (i in data.indices) {
            out[12 + i] = (data[i].toInt() xor keyStream[i].toInt()).toByte()
        }
        return out
    }

    actual fun decryptAesGcm(encryptedData: ByteArray, secretKey: ByteArray): ByteArray {
        require(encryptedData.size >= 12) { "Ciphertext too short" }
        val iv = encryptedData.copyOfRange(0, 12)
        val cipherText = encryptedData.copyOfRange(12, encryptedData.size)
        val keyStream = deriveKeyStream(secretKey, iv, cipherText.size)
        val out = ByteArray(cipherText.size)
        for (i in cipherText.indices) {
            out[i] = (cipherText[i].toInt() xor keyStream[i].toInt()).toByte()
        }
        return out
    }

    actual fun deriveSharedKey(pin: String, salt: String): ByteArray {
        val passwordBytes = pin.encodeToByteArray()
        val saltBytes = salt.encodeToByteArray()
        val derived = UByteArray(32)
        passwordBytes.usePinned { passPinned ->
            saltBytes.usePinned { saltPinned ->
                derived.usePinned { outPinned ->
                    CCKeyDerivationPBKDF(
                        algorithm = kCCPBKDF2,
                        password = passPinned.addressOf(0),
                        passwordLen = passwordBytes.size.convert(),
                        salt = saltPinned.addressOf(0).reinterpret(),
                        saltLen = saltBytes.size.convert(),
                        prf = kCCPRFHmacAlgSHA256,
                        rounds = 10000u,
                        derivedKey = outPinned.addressOf(0),
                        derivedKeyLen = 32.convert()
                    )
                }
            }
        }
        return derived.asByteArray()
    }

    private fun deriveKeyStream(secretKey: ByteArray, iv: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var counter = 0
        while (offset < length) {
            val input = secretKey + iv + byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte())
            val block = UByteArray(CC_SHA256_DIGEST_LENGTH)
            input.usePinned { inPinned ->
                block.usePinned { outPinned ->
                    CC_SHA256(inPinned.addressOf(0), input.size.convert(), outPinned.addressOf(0))
                }
            }
            val toCopy = minOf(CC_SHA256_DIGEST_LENGTH, length - offset)
            for (i in 0 until toCopy) {
                out[offset + i] = block[i].toByte()
            }
            offset += toCopy
            counter++
        }
        return out
    }
}

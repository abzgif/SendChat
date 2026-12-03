package com.bytegif.sendchat.ui.util

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.Image
import platform.Foundation.NSData
import platform.Foundation.dataWithContentsOfFile
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)
actual object ImageBitmapLoader {
    actual fun loadFromPath(filePath: String, maxDimension: Int): ImageBitmap? {
        return runCatching {
            val data = NSData.dataWithContentsOfFile(filePath) ?: return null
            val bytes = data.toByteArray()
            if (bytes.isEmpty()) return null
            Image.makeFromEncoded(bytes).toComposeImageBitmap()
        }.getOrNull()
    }

    actual fun loadFromBase64(base64: String): ImageBitmap? {
        return runCatching {
            val bytes = Base64.decode(base64.trim())
            if (bytes.isEmpty()) return null
            Image.makeFromEncoded(bytes).toComposeImageBitmap()
        }.getOrNull()
    }

    private fun NSData.toByteArray(): ByteArray {
        val len = this.length.toInt()
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, this.length)
        }
        return out
    }
}

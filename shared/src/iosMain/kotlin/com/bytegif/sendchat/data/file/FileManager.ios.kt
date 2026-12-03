package com.bytegif.sendchat.data.file

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.writeToFile
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.max

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual object FileManager {

    private val fm: NSFileManager get() = NSFileManager.defaultManager

    private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), this.size.convert())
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

    actual fun saveFile(directory: String, fileName: String, bytes: ByteArray): String {
        val targetPath = getUniqueFilePath(directory, fileName)
        createDirectories(getParentDirectory(targetPath))
        bytes.toNSData().writeToFile(targetPath, atomically = true)
        return targetPath
    }

    actual fun getUniqueFilePath(directory: String, fileName: String): String {
        createDirectories(directory)
        val name = if (fileName.contains(".")) fileName.substringBeforeLast(".") else fileName
        val ext = if (fileName.contains(".")) "." + fileName.substringAfterLast(".") else ""

        val cleanDir = directory.trimEnd('/')
        var candidate = "$cleanDir/$fileName"
        var counter = 1
        while (fm.fileExistsAtPath(candidate)) {
            candidate = "$cleanDir/$name ($counter)$ext"
            counter++
        }
        return candidate
    }

    actual fun calculateFileSha256(filePath: String): String {
        return runCatching {
            val data = NSData.dataWithContentsOfFile(filePath) ?: return ""
            val bytes = data.toByteArray()
            val digest = UByteArray(CC_SHA256_DIGEST_LENGTH)
            bytes.usePinned { pinned ->
                digest.usePinned { digestPinned ->
                    CC_SHA256(
                        pinned.addressOf(0),
                        bytes.size.convert(),
                        digestPinned.addressOf(0)
                    )
                }
            }
            digest.joinToString("") { it.toString(16).padStart(2, '0') }
        }.getOrDefault("")
    }

    @OptIn(ExperimentalEncodingApi::class)
    actual fun generateImageThumbnailBase64(filePath: String, maxDimension: Int): String? {
        return runCatching {
            val image = UIImage.imageWithContentsOfFile(filePath) ?: return null
            var targetW = 0.0
            var targetH = 0.0
            image.size.let { size ->
                memScoped {
                    // Use CGSize via NSValue or UIImageJPEGRepresentation directly if needed
                }
            }
            // Scale down using UIGraphics if possible, else encode JPEG directly
            val jpegData = UIImageJPEGRepresentation(image, 0.65) ?: return null
            val rawBytes = jpegData.toByteArray()
            Base64.encode(rawBytes)
        }.getOrNull()
    }

    actual fun getFileSize(filePath: String): Long {
        return runCatching {
            val attrs = fm.attributesOfItemAtPath(filePath, null) ?: return 0L
            (attrs[NSFileSize] as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
    }

    actual fun getFileName(filePath: String): String {
        val cleaned = filePath.trimEnd('/')
        val name = cleaned.substringAfterLast('/')
        return name.ifBlank { "file" }
    }

    actual fun openFileReader(filePath: String): PlatformFileReader? {
        val handle = NSFileHandle.fileHandleForReadingAtPath(filePath) ?: return null
        return object : PlatformFileReader {
            override fun read(buffer: ByteArray): Int {
                val data = handle.readDataOfLength(buffer.size.convert())
                val len = data.length.toInt()
                if (len <= 0) return -1
                data.toByteArray().copyInto(buffer, 0, 0, len)
                return len
            }

            override fun close() {
                runCatching { handle.closeFile() }
            }
        }
    }

    actual fun openFileWriter(filePath: String, bufferSize: Int): PlatformFileWriter? {
        return runCatching {
            createDirectories(getParentDirectory(filePath))
            if (!fm.fileExistsAtPath(filePath)) {
                fm.createFileAtPath(filePath, contents = null, attributes = null)
            }
            val handle = NSFileHandle.fileHandleForWritingAtPath(filePath) ?: return null
            object : PlatformFileWriter {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (length <= 0) return
                    val slice = if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, offset + length)
                    handle.writeData(slice.toNSData())
                }

                override fun flush() {
                    runCatching { handle.synchronizeFile() }
                }

                override fun close() {
                    runCatching {
                        handle.synchronizeFile()
                        handle.closeFile()
                    }
                }
            }
        }.getOrNull()
    }

    actual fun createDirectories(dirPath: String): Boolean {
        if (dirPath.isBlank()) return false
        return runCatching {
            fm.createDirectoryAtPath(
                path = dirPath,
                withIntermediateDirectories = true,
                attributes = null,
                error = null
            )
        }.getOrDefault(false)
    }

    actual fun renameFile(fromPath: String, toPath: String): Boolean {
        return runCatching {
            if (fm.fileExistsAtPath(toPath)) {
                fm.removeItemAtPath(toPath, error = null)
            }
            fm.moveItemAtPath(fromPath, toPath = toPath, error = null)
        }.getOrDefault(false)
    }

    actual fun copyFile(fromPath: String, toPath: String): Boolean {
        return runCatching {
            if (fm.fileExistsAtPath(toPath)) {
                fm.removeItemAtPath(toPath, error = null)
            }
            fm.copyItemAtPath(fromPath, toPath = toPath, error = null)
        }.getOrDefault(false)
    }

    actual fun getParentDirectory(filePath: String): String {
        val idx = filePath.trimEnd('/').lastIndexOf('/')
        return if (idx > 0) filePath.substring(0, idx) else ""
    }

    actual fun getTempDirectory(): String {
        return NSTemporaryDirectory().trimEnd('/')
    }

    actual fun isRegularFile(filePath: String): Boolean {
        return fm.fileExistsAtPath(filePath)
    }

    actual fun fileExists(filePath: String): Boolean {
        return fm.fileExistsAtPath(filePath)
    }

    actual fun deleteFile(filePath: String): Boolean {
        return runCatching {
            fm.removeItemAtPath(filePath, error = null)
        }.getOrDefault(false)
    }
}

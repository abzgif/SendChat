package com.bytegif.sendchat.security

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceGray
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGInterpolationNone
import platform.CoreImage.CIContext
import platform.CoreImage.CIFilter
import platform.CoreImage.createCGImage
import platform.CoreImage.filterWithName
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import platform.Foundation.setValue

@OptIn(ExperimentalForeignApi::class)
actual object QrCodeGenerator {
    actual fun generateQrMatrix(content: String, size: Int): Array<BooleanArray> {
        val filter = CIFilter.filterWithName("CIQRCodeGenerator") ?: return Array(size) { BooleanArray(size) }
        val bytes = content.encodeToByteArray()
        val data = bytes.usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), bytes.size.convert())
        }
        filter.setValue(data, forKey = "inputMessage")
        filter.setValue("M", forKey = "inputCorrectionLevel")

        val outputImage = filter.outputImage ?: return Array(size) { BooleanArray(size) }
        val extent = outputImage.extent
        val ciWidth = extent.useContents { this.size.width.toInt() }.coerceAtLeast(1)
        val ciHeight = extent.useContents { this.size.height.toInt() }.coerceAtLeast(1)

        val ciContext = CIContext.context()
        val cgImage = ciContext.createCGImage(outputImage, fromRect = extent) ?: return Array(size) { BooleanArray(size) }

        return try {
            val targetSize = size.coerceAtLeast(ciWidth)
            val matrix = Array(targetSize) { BooleanArray(targetSize) }
            val colorSpace = CGColorSpaceCreateDeviceGray()
            memScoped {
                val pixels = allocArray<UByteVar>(targetSize * targetSize)
                val ctx = CGBitmapContextCreate(
                    data = pixels,
                    width = targetSize.convert(),
                    height = targetSize.convert(),
                    bitsPerComponent = 8.convert(),
                    bytesPerRow = targetSize.convert(),
                    space = colorSpace,
                    bitmapInfo = 0u
                )
                if (ctx != null) {
                    CGContextSetInterpolationQuality(ctx, kCGInterpolationNone)
                    CGContextDrawImage(ctx, CGRectMake(0.0, 0.0, targetSize.toDouble(), targetSize.toDouble()), cgImage)
                    for (y in 0 until targetSize) {
                        for (x in 0 until targetSize) {
                            val lum = pixels[y * targetSize + x].toInt()
                            matrix[y][x] = lum < 128
                        }
                    }
                    CGContextRelease(ctx)
                }
            }
            CGColorSpaceRelease(colorSpace)
            matrix
        } finally {
            CGImageRelease(cgImage)
        }
    }
}

package com.bytegif.sendchat.data.file

interface PlatformFileReader {
    fun read(buffer: ByteArray): Int
    fun close()
}

interface PlatformFileWriter {
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size)
    fun flush()
    fun close()
}

expect object FileManager {
    fun saveFile(directory: String, fileName: String, bytes: ByteArray): String
    fun getUniqueFilePath(directory: String, fileName: String): String
    fun calculateFileSha256(filePath: String): String
    fun generateImageThumbnailBase64(filePath: String, maxDimension: Int = 256): String?
    fun getFileSize(filePath: String): Long
    fun getFileName(filePath: String): String
    fun openFileReader(filePath: String): PlatformFileReader?
    fun openFileWriter(filePath: String, bufferSize: Int = 512 * 1024): PlatformFileWriter?
    fun createDirectories(dirPath: String): Boolean
    fun renameFile(fromPath: String, toPath: String): Boolean
    fun copyFile(fromPath: String, toPath: String): Boolean
    fun getParentDirectory(filePath: String): String
    fun getTempDirectory(): String
    fun isRegularFile(filePath: String): Boolean
    fun fileExists(filePath: String): Boolean
    fun deleteFile(filePath: String): Boolean
}

fun isImageFile(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic")
}

fun getMimeType(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "tar", "gz" -> "application/gzip"
        "mp4", "mov" -> "video/mp4"
        "mp3", "m4a" -> "audio/mpeg"
        "txt" -> "text/plain"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }
}

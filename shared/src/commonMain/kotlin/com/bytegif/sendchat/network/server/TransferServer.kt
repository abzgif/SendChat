package com.bytegif.sendchat.network.server

import com.bytegif.sendchat.data.file.FileManager
import com.bytegif.sendchat.data.file.PlatformFileWriter
import com.bytegif.sendchat.data.file.getMimeType
import com.bytegif.sendchat.data.file.isImageFile
import com.bytegif.sendchat.domain.model.DevicePlatform
import com.bytegif.sendchat.domain.model.Direction
import com.bytegif.sendchat.domain.model.Message
import com.bytegif.sendchat.domain.model.MessageContent
import com.bytegif.sendchat.domain.model.PairedDevice
import com.bytegif.sendchat.domain.model.TransferStatus
import com.bytegif.sendchat.domain.repository.DeviceRepository
import com.bytegif.sendchat.domain.repository.MessageRepository
import com.bytegif.sendchat.domain.repository.SettingsRepository
import com.bytegif.sendchat.network.protocol.ApiResponse
import com.bytegif.sendchat.network.protocol.FileChunkPayload
import com.bytegif.sendchat.network.protocol.FileInitPayload
import com.bytegif.sendchat.network.protocol.MessagePayload
import com.bytegif.sendchat.network.protocol.PairRequest
import com.bytegif.sendchat.network.protocol.PairResponse
import com.bytegif.sendchat.platform.ClipboardManager
import com.bytegif.sendchat.platform.Notifier
import com.bytegif.sendchat.platform.PlatformInfo
import com.bytegif.sendchat.platform.ThreadSafeMap
import com.bytegif.sendchat.platform.currentTimeMillis
import com.bytegif.sendchat.platform.randomUuid
import com.bytegif.sendchat.platform.urlDecodeUtf8
import com.bytegif.sendchat.platform.urlEncodeUtf8
import com.bytegif.sendchat.security.CryptoEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

data class IncomingPairPrompt(
    val request: PairRequest,
    val deferredResponse: CompletableDeferred<PairResponse>
)

class TransferServer(
    private val deviceRepository: DeviceRepository,
    private val messageRepository: MessageRepository,
    private val settingsRepository: SettingsRepository,
    private val clipboardManager: ClipboardManager
) {
    val webShareManager = WebShareManager()
    private val scope = CoroutineScope(Dispatchers.Default)
    private var server: io.ktor.server.engine.EmbeddedServer<*, *>? = null
    private var isRunning: Boolean = false

    var boundPort: Int = 42831
        private set

    private val _incomingPairRequests = MutableSharedFlow<IncomingPairPrompt>(extraBufferCapacity = 10)
    val incomingPairRequests: SharedFlow<IncomingPairPrompt> = _incomingPairRequests.asSharedFlow()

    private val activeReceivingFiles = ThreadSafeMap<String, ReceivingFileState>()

    private data class ReceivingFileState(
        val payload: FileInitPayload,
        val partFilePath: String,
        val finalFilePath: String,
        val writer: PlatformFileWriter,
        var bytesWritten: Long = 0L
    )

    fun cancelReceivingTransfer(transferId: String) {
        val state = activeReceivingFiles.remove(transferId)
        if (state != null) {
            runCatching {
                state.writer.close()
                FileManager.deleteFile(state.partFilePath)
            }
            scope.launch {
                messageRepository.updateMessageStatus(transferId, TransferStatus.Failed("Cancelled by user"))
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun start(port: Int = 42831): Int {
        if (server != null && isRunning) {
            return boundPort
        }
        stop()

        var currentPort = port
        var attempts = 0
        while (!isRunning && attempts < 5) {
            try {
                val s = embeddedServer(CIO, port = currentPort, host = "0.0.0.0") {
                    install(ContentNegotiation) {
                        json(Json {
                            ignoreUnknownKeys = true
                            isLenient = true
                            encodeDefaults = true
                        })
                    }
                    install(CORS) {
                        anyHost()
                        allowHeader("*")
                        allowMethod(io.ktor.http.HttpMethod.Options)
                        allowMethod(io.ktor.http.HttpMethod.Post)
                        allowMethod(io.ktor.http.HttpMethod.Get)
                    }

                    routing {
                        get("/api/ping") {
                            val settings = settingsRepository.getCurrentSettings()
                            val identity = CryptoEngine.getOrCreateDeviceIdentity(settings.deviceId, settings.deviceName)
                            call.respond(
                                PairResponse(
                                    accepted = true,
                                    deviceId = settings.deviceId,
                                    deviceName = settings.deviceName,
                                    platform = PlatformInfo.platform.name,
                                    publicKeyFingerprint = identity.publicKeyFingerprint,
                                    certificatePem = identity.certificatePem
                                )
                            )
                        }

                        post("/api/pair") {
                            val req = call.receive<PairRequest>()
                            val settings = settingsRepository.getCurrentSettings()
                            val identity = CryptoEngine.getOrCreateDeviceIdentity(settings.deviceId, settings.deviceName)

                            val existingPaired = deviceRepository.getPairedDeviceById(req.deviceId)
                            if (existingPaired != null) {
                                val pairedDevice = PairedDevice(
                                    id = req.deviceId,
                                    name = req.deviceName,
                                    platform = DevicePlatform.fromString(req.platform),
                                    publicKeyFingerprint = req.publicKeyFingerprint,
                                    lastKnownIp = call.request.local.remoteAddress,
                                    lastKnownPort = req.port,
                                    pairedAt = existingPaired.pairedAt,
                                    autoSyncClipboard = existingPaired.autoSyncClipboard,
                                    isMuted = existingPaired.isMuted
                                )
                                deviceRepository.savePairedDevice(pairedDevice)

                                call.respond(
                                    PairResponse(
                                        accepted = true,
                                        deviceId = settings.deviceId,
                                        deviceName = settings.deviceName,
                                        platform = PlatformInfo.platform.name,
                                        publicKeyFingerprint = identity.publicKeyFingerprint,
                                        certificatePem = identity.certificatePem
                                    )
                                )
                            } else {
                                val deferred = CompletableDeferred<PairResponse>()
                                _incomingPairRequests.tryEmit(IncomingPairPrompt(req, deferred))

                                val response = deferred.await()
                                if (response.accepted) {
                                    val pairedDevice = PairedDevice(
                                        id = req.deviceId,
                                        name = req.deviceName,
                                        platform = DevicePlatform.fromString(req.platform),
                                        publicKeyFingerprint = req.publicKeyFingerprint,
                                        lastKnownIp = call.request.local.remoteAddress,
                                        lastKnownPort = req.port,
                                        pairedAt = currentTimeMillis(),
                                        autoSyncClipboard = false,
                                        isMuted = false
                                    )
                                    deviceRepository.savePairedDevice(pairedDevice)
                                }
                                call.respond(response)
                            }
                        }

                        post("/api/message") {
                            val msgPayload = call.receive<MessagePayload>()
                            val paired = deviceRepository.getPairedDeviceById(msgPayload.senderDeviceId)
                            val senderName = paired?.name ?: "Remote Device"
                            val isMuted = paired?.isMuted ?: false

                            val content: MessageContent = if (msgPayload.type == "CLIPBOARD") {
                                val clipText = msgPayload.text
                                val settings = settingsRepository.getCurrentSettings()
                                if (settings.autoSyncClipboardGlobal || (paired?.autoSyncClipboard == true)) {
                                    clipboardManager.setText(clipText)
                                }
                                Notifier.showNotification("Clipboard Received", "Copied text from $senderName", msgPayload.senderDeviceId, isMuted = isMuted)
                                MessageContent.Clipboard(clipText)
                            } else {
                                Notifier.showNotification(senderName, msgPayload.text, msgPayload.senderDeviceId, isMuted = isMuted)
                                MessageContent.Text(msgPayload.text)
                            }

                            val message = Message(
                                id = msgPayload.messageId,
                                deviceId = msgPayload.senderDeviceId,
                                content = content,
                                direction = Direction.RECEIVED,
                                status = TransferStatus.Completed,
                                timestamp = msgPayload.timestamp
                            )
                            messageRepository.insertMessage(message)
                            call.respond(ApiResponse(success = true))
                        }

                        post("/api/file/init") {
                            try {
                                val fileInit = call.receive<FileInitPayload>()
                                val settings = settingsRepository.getCurrentSettings()
                                val configuredDir = settings.downloadDirectory.ifBlank {
                                    PlatformInfo.getDefaultDownloadDirectory()
                                }

                                val candidateDirs = listOf(
                                    configuredDir,
                                    PlatformInfo.getDefaultDownloadDirectory(),
                                    FileManager.getTempDirectory()
                                ).distinct()

                                var finalFilePath = ""
                                var partFilePath = ""
                                var writer: PlatformFileWriter? = null

                                for (dir in candidateDirs) {
                                    val candidateFinal = FileManager.getUniqueFilePath(dir, fileInit.fileName)
                                    val candidatePart = "$candidateFinal.part"
                                    FileManager.createDirectories(FileManager.getParentDirectory(candidateFinal))
                                    FileManager.deleteFile(candidatePart)
                                    val w = FileManager.openFileWriter(candidatePart, 512 * 1024)
                                    if (w != null) {
                                        finalFilePath = candidateFinal
                                        partFilePath = candidatePart
                                        writer = w
                                        break
                                    }
                                }

                                if (writer == null) {
                                    call.respond(HttpStatusCode.InternalServerError, ApiResponse(success = false, message = "Storage error: no writable directory"))
                                    return@post
                                }

                                activeReceivingFiles[fileInit.transferId] = ReceivingFileState(
                                    payload = fileInit,
                                    partFilePath = partFilePath,
                                    finalFilePath = finalFilePath,
                                    writer = writer
                                )

                                val initialContent: MessageContent = if (fileInit.isImage) {
                                    MessageContent.ImageAttachment(
                                        fileName = fileInit.fileName,
                                        fileSize = fileInit.fileSize,
                                        filePath = "",
                                        thumbnailBase64 = fileInit.thumbnailBase64
                                    )
                                } else {
                                    MessageContent.FileAttachment(
                                        fileName = fileInit.fileName,
                                        fileSize = fileInit.fileSize,
                                        filePath = "",
                                        mimeType = fileInit.mimeType,
                                        fileHash = fileInit.fileHash
                                    )
                                }

                                val message = Message(
                                    id = fileInit.transferId,
                                    deviceId = fileInit.senderDeviceId,
                                    content = initialContent,
                                    direction = Direction.RECEIVED,
                                    status = TransferStatus.InProgress(0f, 0L, fileInit.fileSize),
                                    timestamp = fileInit.timestamp
                                )
                                messageRepository.insertMessage(message)
                                call.respond(ApiResponse(success = true))
                            } catch (e: Throwable) {
                                call.respond(HttpStatusCode.InternalServerError, ApiResponse(success = false, message = e.message ?: "Init error"))
                            }
                        }

                        post("/api/file/chunk") {
                            try {
                                val chunk = call.receive<FileChunkPayload>()
                                val state = activeReceivingFiles[chunk.transferId]
                                if (state == null) {
                                    val existingMsg = messageRepository.getMessageById(chunk.transferId)
                                    if (existingMsg != null && existingMsg.status is TransferStatus.Completed) {
                                        val filePath = when (val c = existingMsg.content) {
                                            is MessageContent.FileAttachment -> c.filePath
                                            is MessageContent.ImageAttachment -> c.filePath
                                            else -> ""
                                        }
                                        call.respond(ApiResponse(success = true, message = filePath))
                                        return@post
                                    }
                                    call.respond(HttpStatusCode.BadRequest, ApiResponse(success = false, message = "Transfer not found"))
                                    return@post
                                }

                                if (chunk.chunkDataBase64.isNotBlank()) {
                                    val bytes = runCatching {
                                        Base64.decode(chunk.chunkDataBase64.trim())
                                    }.getOrDefault(ByteArray(0))
                                    if (bytes.isNotEmpty()) {
                                        state.writer.write(bytes, 0, bytes.size)
                                        state.bytesWritten += bytes.size
                                    }
                                }

                                val progress = if (state.payload.fileSize > 0) {
                                    (state.bytesWritten.toFloat() / state.payload.fileSize).coerceIn(0f, 1f)
                                } else 1f

                                if (!chunk.isLast) {
                                    messageRepository.updateMessageStatus(
                                        chunk.transferId,
                                        TransferStatus.InProgress(progress, state.bytesWritten, state.payload.fileSize)
                                    )
                                    call.respond(ApiResponse(success = true))
                                } else {
                                    runCatching { state.writer.flush() }
                                    runCatching { state.writer.close() }

                                    if (FileManager.fileExists(state.finalFilePath)) {
                                        FileManager.deleteFile(state.finalFilePath)
                                    }
                                    val renamed = FileManager.renameFile(state.partFilePath, state.finalFilePath)
                                    if (!renamed) {
                                        if (FileManager.copyFile(state.partFilePath, state.finalFilePath)) {
                                            FileManager.deleteFile(state.partFilePath)
                                        }
                                    }

                                    activeReceivingFiles.remove(chunk.transferId)

                                    messageRepository.updateMessageFilePath(chunk.transferId, state.finalFilePath)
                                    messageRepository.updateMessageStatus(chunk.transferId, TransferStatus.Completed)

                                    PlatformInfo.scanMediaFile(state.finalFilePath)

                                    val paired = deviceRepository.getPairedDeviceById(state.payload.senderDeviceId)
                                    val senderName = paired?.name ?: "Remote Device"
                                    val isMuted = paired?.isMuted ?: false
                                    val fileType = if (state.payload.isImage) "image" else "file"
                                    Notifier.showNotification("Received $fileType", "${state.payload.fileName} from $senderName", state.payload.senderDeviceId, isMuted = isMuted)

                                    call.respond(ApiResponse(success = true, message = state.finalFilePath))
                                }
                            } catch (e: Throwable) {
                                call.respond(HttpStatusCode.InternalServerError, ApiResponse(success = false, message = e.message ?: "Chunk error"))
                            }
                        }

                        // Local Web Share endpoints
                        get("/") {
                            val remoteIp = call.request.local.remoteAddress
                            val webDevice = PairedDevice(
                                id = "web_browser",
                                name = "Web Browser",
                                platform = DevicePlatform.WEBPAGE,
                                publicKeyFingerprint = "",
                                lastKnownIp = remoteIp,
                                lastKnownPort = 0,
                                pairedAt = currentTimeMillis(),
                                autoSyncClipboard = false,
                                isMuted = false
                            )
                            deviceRepository.savePairedDevice(webDevice)
                            val settings = settingsRepository.getCurrentSettings()
                            call.respondText(webShareManager.getHtml(settings.deviceName), ContentType.Text.Html)
                        }

                        get("/web") {
                            val remoteIp = call.request.local.remoteAddress
                            val webDevice = PairedDevice(
                                id = "web_browser",
                                name = "Web Browser",
                                platform = DevicePlatform.WEBPAGE,
                                publicKeyFingerprint = "",
                                lastKnownIp = remoteIp,
                                lastKnownPort = 0,
                                pairedAt = currentTimeMillis(),
                                autoSyncClipboard = false,
                                isMuted = false
                            )
                            deviceRepository.savePairedDevice(webDevice)
                            val settings = settingsRepository.getCurrentSettings()
                            call.respondText(webShareManager.getHtml(settings.deviceName), ContentType.Text.Html)
                        }

                        get("/api/web/files") {
                            call.respond(webShareManager.sharedFiles.value)
                        }

                        get("/api/web/messages") {
                            try {
                                val messages = messageRepository.getMessagesForDevice("web_browser").first()
                                val dtos = messages.map { msg ->
                                    val fromApp = msg.direction == Direction.SENT
                                    val isFile = msg.content is MessageContent.FileAttachment || msg.content is MessageContent.ImageAttachment
                                    val fileName = when (val c = msg.content) {
                                        is MessageContent.FileAttachment -> c.fileName
                                        is MessageContent.ImageAttachment -> c.fileName
                                        else -> null
                                    }
                                    val fileSize = when (val c = msg.content) {
                                        is MessageContent.FileAttachment -> c.fileSize
                                        is MessageContent.ImageAttachment -> c.fileSize
                                        else -> null
                                    }
                                    val text = when (val c = msg.content) {
                                        is MessageContent.Text -> c.text
                                        is MessageContent.Clipboard -> c.text
                                        is MessageContent.FileAttachment -> c.fileName
                                        is MessageContent.ImageAttachment -> c.fileName
                                    }
                                    val sharedFile = if (isFile) {
                                        val filePath = when (val c = msg.content) {
                                            is MessageContent.FileAttachment -> c.filePath
                                            is MessageContent.ImageAttachment -> c.filePath
                                            else -> ""
                                        }
                                        webShareManager.sharedFiles.value.firstOrNull { it.filePath == filePath }
                                            ?: if (filePath.isNotBlank()) webShareManager.addFile(filePath) else null
                                    } else null

                                    WebChatMessage(
                                        id = msg.id,
                                        text = text,
                                        fromApp = fromApp,
                                        timestamp = msg.timestamp,
                                        isFile = isFile,
                                        fileName = fileName,
                                        fileSize = fileSize,
                                        fileDownloadId = sharedFile?.id
                                    )
                                }
                                call.respond(dtos)
                            } catch (e: Throwable) {
                                call.respond(emptyList<WebChatMessage>())
                            }
                        }

                        get("/api/web/download/{id}") {
                            val id = call.parameters["id"] ?: ""
                            val shared = webShareManager.getFile(id)
                            if (shared == null) {
                                call.respond(HttpStatusCode.NotFound, "File not found")
                                return@get
                            }
                            val reader = FileManager.openFileReader(shared.filePath)
                            if (reader == null) {
                                call.respond(HttpStatusCode.NotFound, "File missing or unreadable")
                                return@get
                            }
                            val encodedFileName = urlEncodeUtf8(shared.name).replace("+", "%20")
                            call.response.header(
                                HttpHeaders.ContentDisposition,
                                "attachment; filename=\"${shared.name.replace("\"", "\\\"")}\"; filename*=UTF-8''$encodedFileName"
                            )
                            if (shared.size > 0) {
                                call.response.header(HttpHeaders.ContentLength, shared.size.toString())
                            }
                            call.respondBytesWriter(
                                contentType = ContentType.Application.OctetStream,
                                status = HttpStatusCode.OK
                            ) {
                                try {
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        val count = reader.read(buffer)
                                        if (count <= 0) break
                                        writeFully(buffer, 0, count)
                                    }
                                } finally {
                                    reader.close()
                                }
                            }
                        }

                        post("/api/web/upload") {
                            try {
                                val encodedName = call.request.header("X-Filename") ?: "shared_file"
                                val fileName = runCatching { urlDecodeUtf8(encodedName) }.getOrDefault(encodedName)
                                val settings = settingsRepository.getCurrentSettings()
                                val configuredDir = settings.downloadDirectory.ifBlank {
                                    PlatformInfo.getDefaultDownloadDirectory()
                                }
                                val finalFilePath = FileManager.getUniqueFilePath(configuredDir, fileName)
                                FileManager.createDirectories(FileManager.getParentDirectory(finalFilePath))

                                val writer = FileManager.openFileWriter(finalFilePath, 256 * 1024)
                                    ?: error("Could not open destination file")

                                try {
                                    val channel = call.receiveChannel()
                                    val buffer = ByteArray(64 * 1024)
                                    while (!channel.isClosedForRead) {
                                        val count = channel.readAvailable(buffer, 0, buffer.size)
                                        if (count < 0) break
                                        if (count > 0) {
                                            writer.write(buffer, 0, count)
                                        }
                                    }
                                    writer.flush()
                                } finally {
                                    writer.close()
                                }

                                val isImage = isImageFile(fileName)
                                val actualSize = FileManager.getFileSize(finalFilePath)
                                val transferId = randomUuid()

                                val webDevice = PairedDevice(
                                    id = "web_browser",
                                    name = "Web Browser",
                                    platform = DevicePlatform.WEBPAGE,
                                    publicKeyFingerprint = "",
                                    lastKnownIp = call.request.local.remoteAddress,
                                    lastKnownPort = 0,
                                    pairedAt = currentTimeMillis(),
                                    autoSyncClipboard = false,
                                    isMuted = false
                                )
                                deviceRepository.savePairedDevice(webDevice)

                                val content = if (isImage) {
                                    MessageContent.ImageAttachment(
                                        fileName = fileName,
                                        fileSize = actualSize,
                                        filePath = finalFilePath,
                                        thumbnailBase64 = FileManager.generateImageThumbnailBase64(finalFilePath, 512)
                                    )
                                } else {
                                    MessageContent.FileAttachment(
                                        fileName = fileName,
                                        fileSize = actualSize,
                                        filePath = finalFilePath,
                                        mimeType = getMimeType(fileName),
                                        fileHash = ""
                                    )
                                }

                                val message = Message(
                                    id = transferId,
                                    deviceId = "web_browser",
                                    content = content,
                                    direction = Direction.RECEIVED,
                                    status = TransferStatus.Completed,
                                    timestamp = currentTimeMillis()
                                )
                                messageRepository.insertMessage(message)
                                PlatformInfo.scanMediaFile(finalFilePath)
                                Notifier.showNotification("Web Browser", "Received $fileName", "web_browser", isMuted = false)
                                call.respond(ApiResponse(success = true, message = finalFilePath))
                            } catch (e: Throwable) {
                                call.respond(HttpStatusCode.InternalServerError, ApiResponse(success = false, message = e.message ?: "Upload failed"))
                            }
                        }

                        post("/api/web/message") {
                            try {
                                val req = call.receive<WebMessageRequest>()
                                val transferId = randomUuid()

                                val webDevice = PairedDevice(
                                    id = "web_browser",
                                    name = "Web Browser",
                                    platform = DevicePlatform.WEBPAGE,
                                    publicKeyFingerprint = "",
                                    lastKnownIp = call.request.local.remoteAddress,
                                    lastKnownPort = 0,
                                    pairedAt = currentTimeMillis(),
                                    autoSyncClipboard = false,
                                    isMuted = false
                                )
                                deviceRepository.savePairedDevice(webDevice)

                                val message = Message(
                                    id = transferId,
                                    deviceId = "web_browser",
                                    content = MessageContent.Text(req.text),
                                    direction = Direction.RECEIVED,
                                    status = TransferStatus.Completed,
                                    timestamp = currentTimeMillis()
                                )
                                messageRepository.insertMessage(message)
                                Notifier.showNotification("Web Browser", req.text, "web_browser", isMuted = false)
                                call.respond(ApiResponse(success = true))
                            } catch (e: Throwable) {
                                call.respond(HttpStatusCode.InternalServerError, ApiResponse(success = false, message = e.message ?: "Message failed"))
                            }
                        }
                    }
                }
                this.server = s
                s.start(wait = false)
                boundPort = currentPort
                isRunning = true
            } catch (e: Throwable) {
                attempts++
                currentPort++
                runCatching { this.server?.stop(100, 500) }
                this.server = null
            }
        }
        return boundPort
    }

    suspend fun stop() {
        isRunning = false
        runCatching { server?.stop(500, 1000) }
        server = null
        for (state in activeReceivingFiles.values()) {
            runCatching {
                state.writer.close()
                FileManager.deleteFile(state.partFilePath)
            }
        }
        activeReceivingFiles.clear()
    }
}

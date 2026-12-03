package com.bytegif.sendchat.ui

import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import com.bytegif.sendchat.data.db.DriverFactory
import com.bytegif.sendchat.data.file.FileManager
import com.bytegif.sendchat.platform.randomUuid
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToFile
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

@OptIn(ExperimentalForeignApi::class)
fun MainViewController(): UIViewController {
    val container = AppContainer(DriverFactory())

    var activeDelegate: NSObject? = null

    fun presentPicker(vc: UIViewController) {
        val root = UIApplication.sharedApplication.keyWindow?.rootViewController ?: return
        var top = root
        while (top.presentedViewController != null) {
            top = top.presentedViewController!!
        }
        top.presentViewController(vc, animated = true, completion = null)
    }

    fun copyUrlToTemp(url: NSURL): String? {
        val accessing = url.startAccessingSecurityScopedResource()
        return try {
            val data = NSData.dataWithContentsOfURL(url) ?: return null
            val name = url.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "shared_${randomUuid().take(8)}"
            val tempDir = "${FileManager.getTempDirectory()}/picked"
            val destPath = FileManager.getUniqueFilePath(tempDir, name)
            if (data.writeToFile(destPath, atomically = true)) destPath else null
        } finally {
            if (accessing) url.stopAccessingSecurityScopedResource()
        }
    }

    fun pickDocuments(onPicked: (List<String>) -> Unit) {
        val picker = UIDocumentPickerViewController(
            forOpeningContentTypes = listOf(UTTypeItem),
            asCopy = true
        ).apply {
            allowsMultipleSelection = true
        }
        val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
            override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                val paths = didPickDocumentsAtURLs.mapNotNull { item ->
                    val url = item as? NSURL ?: return@mapNotNull null
                    url.path?.takeIf { NSFileManager.defaultManager.fileExistsAtPath(it) } ?: copyUrlToTemp(url)
                }
                if (paths.isNotEmpty()) {
                    onPicked(paths)
                }
                activeDelegate = null
            }

            override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                activeDelegate = null
            }
        }
        activeDelegate = delegate
        picker.delegate = delegate
        presentPicker(picker)
    }

    fun pickImages(onPicked: (List<String>) -> Unit) {
        val config = PHPickerConfiguration().apply {
            selectionLimit = 0
            filter = PHPickerFilter.imagesFilter()
        }
        val picker = PHPickerViewController(configuration = config)
        val delegate = object : NSObject(), PHPickerViewControllerDelegateProtocol {
            override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
                picker.dismissViewControllerAnimated(true, completion = null)
                val results = didFinishPicking.filterIsInstance<PHPickerResult>()
                if (results.isEmpty()) {
                    activeDelegate = null
                    return
                }
                val collected = mutableListOf<String>()
                var remaining = results.size
                for (result in results) {
                    val provider = result.itemProvider
                    if (provider.hasItemConformingToTypeIdentifier("public.image")) {
                        provider.loadFileRepresentationForTypeIdentifier("public.image") { url, _ ->
                            val copied = url?.let { copyUrlToTemp(it) }
                            dispatch_async(dispatch_get_main_queue()) {
                                if (copied != null) collected.add(copied)
                                remaining--
                                if (remaining == 0) {
                                    if (collected.isNotEmpty()) onPicked(collected.toList())
                                    activeDelegate = null
                                }
                            }
                        }
                    } else {
                        dispatch_async(dispatch_get_main_queue()) {
                            remaining--
                            if (remaining == 0) {
                                if (collected.isNotEmpty()) onPicked(collected.toList())
                                activeDelegate = null
                            }
                        }
                    }
                }
            }
        }
        activeDelegate = delegate
        picker.delegate = delegate
        presentPicker(picker)
    }

    return ComposeUIViewController {
        val appContainer = remember { container }
        App(
            container = appContainer,
            onPickFiles = {
                pickDocuments { paths ->
                    appContainer.chatViewModel.sendFiles(paths)
                }
            },
            onPickImages = {
                pickImages { paths ->
                    appContainer.chatViewModel.sendFiles(paths)
                }
            },
            onPickDownloadDir = null,
            onPickWebShareFiles = {
                pickDocuments { paths ->
                    paths.forEach { path ->
                        appContainer.transferManager.webShareManager.addFile(path)
                    }
                }
            }
        )
    }
}

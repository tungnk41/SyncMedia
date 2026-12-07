package com.appx.syncmedia

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import kotlin.math.abs

class FileSyncer {

    interface SyncProgressListener {
        fun onProgressUpdate(progress: Int, current: Int, total: Int)
        fun onSyncComplete(synced: Int, total: Int)
    }

    private data class SyncContext(
        val totalFiles: Int,
        var copiedFiles: Int = 0
    )

    @Throws(IOException::class)
    fun sync(
        context: Context,
        sourceDir: DocumentFile,
        destDir: DocumentFile,
        listener: SyncProgressListener,
        flush: Boolean = false
    ) {
        Log.d(TAG, "Starting sync (flush=$flush) from ${sourceDir.uri} to ${destDir.uri}")

        val sourceTree = treeId(sourceDir.uri)
        val destTree = treeId(destDir.uri)
        if (sourceTree != null && destTree != null &&
            (sourceTree == destTree ||
                destTree.startsWith("$sourceTree/") ||
                sourceTree.startsWith("$destTree/"))
        ) {
            throw IOException("Source and destination folders overlap")
        }
        if (sourceDir.listFiles().none { !isHidden(it) }) {
            throw IOException("Source folder is empty; refusing to wipe destination")
        }

        if (flush) {
            Log.i(TAG, "Flushing destination directory")
            for (child in destDir.listFiles()) {
                deleteRecursively(child)
            }
        }

        val totalFiles = countFiles(sourceDir, destDir)
        val syncContext = SyncContext(totalFiles)

        // Initial update to show 0% progress and total file count
        listener.onProgressUpdate(0, 0, totalFiles)

        syncDirectory(context, sourceDir, destDir, listener, syncContext)
        listener.onSyncComplete(syncContext.copiedFiles, totalFiles)
        Log.d(TAG, "Sync finished. Copied ${syncContext.copiedFiles} of $totalFiles files.")
    }

    private fun deleteRecursively(file: DocumentFile) {
        if (file.isDirectory) {
            for (child in file.listFiles()) {
                deleteRecursively(child)
            }
        }
        if (!file.delete()) {
            Log.w(TAG, "Failed to delete ${file.uri}")
        }
    }

    private fun treeId(uri: Uri): String? =
        if (DocumentsContract.isTreeUri(uri)) DocumentsContract.getTreeDocumentId(uri) else null

    private fun needsCopy(source: DocumentFile, dest: DocumentFile?): Boolean {
        if (dest == null || dest.isDirectory) return true
        return differs(source.length(), source.lastModified(), dest.length(), dest.lastModified())
    }

    internal fun differs(srcLen: Long, srcMod: Long, dstLen: Long, dstMod: Long): Boolean {
        if (srcLen != dstLen) return true
        // Providers may round mtime (FAT stores 2s steps); 0 means unknown, so fall back to size only.
        return srcMod > 0 && dstMod > 0 && abs(srcMod - dstMod) > MTIME_TOLERANCE_MS
    }

    private fun countFiles(sourceDir: DocumentFile, destDir: DocumentFile? = null): Int {
        var count = 0
        if (sourceDir.isDirectory) {
            val sourceFiles = sourceDir.listFiles()
            val destFilesByName = destDir?.listFiles()?.associateBy { it.name } ?: emptyMap()

            for (file in sourceFiles) {
                if (isHidden(file)) continue
                val fileName = file.name ?: continue

                if (file.isDirectory) {
                    val existingDestDir = destFilesByName[fileName]?.takeIf { it.isDirectory }
                    count += countFiles(file, existingDestDir)
                } else {
                    if (needsCopy(file, destFilesByName[fileName])) {
                        count++
                    }
                }
            }
        }
        return count
    }

    @Throws(IOException::class)
    private fun syncDirectory(
        context: Context,
        source: DocumentFile,
        destination: DocumentFile,
        listener: SyncProgressListener,
        syncContext: SyncContext
    ) {
        if (!source.isDirectory) {
            return
        }

        val sourceFiles = source.listFiles()
        val destFiles = destination.listFiles()

        val sourceEntriesByName = sourceFiles
            .filter { !isHidden(it) }
            .mapNotNull { entry -> entry.name?.let { it to entry } }
            .toMap()

        val destEntriesByName = destFiles
            .mapNotNull { entry -> entry.name?.let { it to entry } }
            .toMap()

        // Delete extra entries in destination
        for (destEntry in destFiles) {
            val destName = destEntry.name ?: continue
            if (destName.startsWith(".")) continue
            if (!sourceEntriesByName.containsKey(destName)) {
                Log.d(TAG, "Deleting extra entry in destination: $destName")
                deleteRecursively(destEntry)
            }
        }

        // Sync files and directories
        for ((fileName, sourceFile) in sourceEntriesByName) {
            val existingDestEntry = destEntriesByName[fileName]
            val targetFile: DocumentFile?

            if (sourceFile.isDirectory) {
                targetFile = if (existingDestEntry != null) {
                    if (!existingDestEntry.isDirectory) {
                        deleteRecursively(existingDestEntry)
                        destination.createDirectory(fileName)
                    } else {
                        existingDestEntry
                    }
                } else {
                    Log.i(TAG, "Creating directory: $fileName")
                    destination.createDirectory(fileName)
                }

                if (targetFile != null) {
                    syncDirectory(context, sourceFile, targetFile, listener, syncContext)
                } else {
                    Log.e(TAG, "Failed to create or access directory: $fileName")
                }
            } else { // It's a file
                targetFile = if (existingDestEntry != null) {
                    if (existingDestEntry.isDirectory) {
                        deleteRecursively(existingDestEntry)
                        destination.createFile(sourceFile.type ?: "application/octet-stream", fileName)
                    } else {
                        existingDestEntry
                    }
                } else {
                    destination.createFile(sourceFile.type ?: "application/octet-stream", fileName)
                }

                if (targetFile != null) {
                    if (needsCopy(sourceFile, existingDestEntry)) {
                        copyFile(context, sourceFile, targetFile, listener, syncContext)
                    } else {
                        Log.d(TAG, "Up to date: $fileName")
                    }
                } else {
                    Log.e(TAG, "Failed to create or access file: $fileName")
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun copyFile(
        context: Context,
        source: DocumentFile,
        destination: DocumentFile,
        listener: SyncProgressListener,
        syncContext: SyncContext
    ) {
        val fileName = source.name ?: "unknown"
        // Open the input first so an unreadable source never destroys the existing destination copy.
        context.contentResolver.openInputStream(source.uri)?.use { inputStream ->
            try {
                context.contentResolver.openOutputStream(destination.uri, "wt")?.use { outputStream ->
                    inputStream.copyTo(outputStream)
                } ?: throw IOException("Cannot open output stream")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to copy $fileName, deleting partial file", e)
                destination.delete()
                return
            }
            syncContext.copiedFiles++
            Log.i(TAG, "[${syncContext.copiedFiles}/${syncContext.totalFiles}] Synced: $fileName")
            val progress = if (syncContext.totalFiles > 0) {
                (syncContext.copiedFiles * 100 / syncContext.totalFiles)
            } else {
                100
            }
            listener.onProgressUpdate(progress, syncContext.copiedFiles, syncContext.totalFiles)
        } ?: Log.e(TAG, "Could not open input stream for $fileName")
    }

    private fun isHidden(file: DocumentFile): Boolean {
        return file.name?.startsWith(".") == true
    }

    companion object {
        private const val TAG = "FileSyncer"
        private const val MTIME_TOLERANCE_MS = 2000L
    }
}

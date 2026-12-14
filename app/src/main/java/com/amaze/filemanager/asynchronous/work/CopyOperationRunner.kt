/*
 * Copyright (C) 2014-2026 Arpit Khurana <arpitkh96@gmail.com>, Vishal Nehra <vishalmeham2@gmail.com>,
 * Emmanuel Messulam<emmanuelbendavid@gmail.com>, Raymond Lai <airwave209gt at gmail.com> and Contributors.
 *
 * This file is part of Amaze File Manager.
 *
 * Amaze File Manager is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.amaze.filemanager.asynchronous.work

import android.content.Context
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.fileoperations.exceptions.ShellNotRunningException
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.fileoperations.utils.OnLowMemory
import com.amaze.filemanager.fileoperations.utils.UpdatePosition
import com.amaze.filemanager.filesystem.FilenameHelper
import com.amaze.filemanager.filesystem.HybridFile
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.filesystem.Operations
import com.amaze.filemanager.filesystem.cloud.CloudUtil
import com.amaze.filemanager.filesystem.files.FileUtils
import com.amaze.filemanager.filesystem.files.GenericCopyUtil
import com.amaze.filemanager.filesystem.files.MediaConnectionUtils
import com.amaze.filemanager.filesystem.root.CopyFilesCommand
import com.amaze.filemanager.filesystem.root.MoveFileCommand
import com.amaze.filemanager.utils.DataUtils
import com.amaze.filemanager.utils.ProgressHandler
import com.cloudrail.si.interfaces.CloudStorage
import jcifs.smb.SmbException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class CopyOperationRunner(
    context: Context,
    private val progressReporter: OperationProgressReporter,
    private val cancellationChecker: OperationCancellationChecker,
    private val cancellationPollMillis: Long = CANCELLATION_POLL_MILLIS,
    private val onLowMemory: () -> Unit = {},
    private val deleteMoveSources: Boolean = true,
    private val enableFastMoveOptimization: Boolean = true,
    private val copyFile: (
        (
            HybridFileParcelable,
            HybridFile,
            ProgressHandler,
            UpdatePosition,
        ) -> Unit
    )? = null,
) {
    private val applicationContext = context.applicationContext

    suspend fun run(request: CopyRequest): CopyOperationResult =
        coroutineScope {
            request.validate()
            require(request.sources.isNotEmpty()) { "Copy source details are required." }
            require(request.conflictSetting != ConflictSetting.ASK) {
                "Copy conflicts must be resolved before scheduling work."
            }
            require(cancellationPollMillis > 0) { "Cancellation polling interval must be positive." }
            cancellationChecker.throwIfCancellationRequested()

            val sourceFiles = request.sources.map(::toHybridFileParcelable)
            val bytesTotal =
                withContext(Dispatchers.IO) {
                    FileUtils.getTotalBytes(ArrayList(sourceFiles), applicationContext)
                }
            val progressHandler =
                ProgressHandler().apply {
                    sourceSize = sourceFiles.size
                    totalSize = bytesTotal
                }
            val workerJob = currentCoroutineContext()[Job]
            val cancellationMonitor =
                launch {
                    while (isActive) {
                        if (cancellationChecker.isCancellationRequested()) {
                            progressHandler.cancelled = true
                            break
                        }
                        delay(cancellationPollMillis)
                    }
                }
            cancellationMonitor.invokeOnCompletion { progressHandler.cancelled = true }

            val progressUpdates = Channel<Pair<OperationProgress, Boolean>>(Channel.CONFLATED)
            val progressJob =
                launch {
                    for ((progress, isFinal) in progressUpdates) {
                        progressReporter.report(progress, finalUpdate = isFinal)
                    }
                }
            val failedPaths = CopyOnWriteArrayList<String>()
            val copiedSources = ArrayList<HybridFileParcelable>()
            val movedWithoutCopy = HashSet<String>()
            var bytesCompleted = 0L
            var itemsCompleted = 0L
            var currentItem: String? = sourceFiles.firstOrNull()?.getName(applicationContext)

            fun publishProgress(finalUpdate: Boolean = false) {
                check(
                    progressUpdates.trySend(
                        OperationProgress(
                            itemsTotal = sourceFiles.size.toLong(),
                            itemsCompleted = itemsCompleted,
                            bytesTotal = bytesTotal,
                            bytesCompleted = bytesCompleted,
                            currentItem = currentItem,
                        ) to finalUpdate,
                    ).isSuccess,
                ) { "Unable to report copy progress." }
            }

            val updatePosition =
                UpdatePosition { bytes ->
                    bytesCompleted += bytes
                    publishProgress()
                }

            suspend fun checkCancellation() {
                cancellationChecker.throwIfCancellationRequested()
                if (progressHandler.cancelled || workerJob?.isActive == false) {
                    throw CancellationException("Copy operation was cancelled.")
                }
            }

            suspend fun copyEntry(
                source: HybridFileParcelable,
                target: HybridFile,
            ) {
                checkCancellation()
                currentItem = source.getName(applicationContext)
                publishProgress()
                if (!Operations.isFileNameValid(currentItem) ||
                    (source.isDirectory && Operations.isCopyLoopPossible(source, target))
                ) {
                    failedPaths.add(source.path)
                    return
                }

                if ((source.mode == OpenMode.ROOT || target.mode == OpenMode.ROOT) && request.rootExplorer) {
                    checkCancellation()
                    withContext(Dispatchers.IO) {
                        if (request.move) {
                            MoveFileCommand.moveFile(source.path, target.path)
                            check(target.exists(applicationContext) && !source.exists(applicationContext)) {
                                "Unable to verify root move target."
                            }
                            movedWithoutCopy.add(source.path)
                        } else {
                            CopyFilesCommand.copyFiles(source.path, target.path)
                            check(target.exists(applicationContext)) {
                                "Unable to verify root copy target."
                            }
                        }
                        MediaConnectionUtils.scanFiles(applicationContext, arrayOf(target))
                    }
                    bytesCompleted += source.getSize()
                    publishProgress()
                    return
                }

                if (source.isDirectory) {
                    withContext(Dispatchers.IO) {
                        if (!target.exists()) target.mkdir(applicationContext)
                        target.setLastModified(source.lastModified())
                    }
                    val children =
                        withContext(Dispatchers.IO) {
                            source.listFiles(applicationContext, false)
                        }
                    children.forEach { child ->
                        checkCancellation()
                        val childTarget =
                            HybridFile(
                                target.mode,
                                target.path,
                                child.getName(applicationContext),
                                child.isDirectory,
                            )
                        copyEntry(child, childTarget)
                    }
                    check(withContext(Dispatchers.IO) { target.exists(applicationContext) }) {
                        "Unable to verify copied directory."
                    }
                } else {
                    val moved =
                        request.move &&
                            enableFastMoveOptimization &&
                            tryMoveWithoutCopy(source, target)
                    if (moved) {
                        movedWithoutCopy.add(source.path)
                        bytesCompleted += source.getSize()
                        publishProgress()
                    } else {
                        withContext(Dispatchers.IO) {
                            val fileCopy = copyFile
                            if (fileCopy == null) {
                                GenericCopyUtil(applicationContext, progressHandler)
                                    .copy(
                                        source,
                                        target,
                                        OnLowMemory { onLowMemory() },
                                        updatePosition,
                                    )
                            } else {
                                fileCopy(source, target, progressHandler, updatePosition)
                            }
                            target.setLastModified(source.lastModified())
                            check(target.exists(applicationContext)) {
                                "Unable to verify copied file."
                            }
                        }
                    }
                }
            }

            try {
                for ((index, source) in sourceFiles.withIndex()) {
                    checkCancellation()
                    val target =
                        HybridFile(
                            request.openMode,
                            request.targetPath,
                            source.getName(applicationContext),
                            source.isDirectory,
                        )
                    val resolvedTarget = resolveConflict(target, request.conflictSetting)
                    if (resolvedTarget == null) {
                        itemsCompleted++
                        publishProgress()
                        continue
                    }

                    try {
                        copyEntry(source, resolvedTarget)
                    } catch (exception: IOException) {
                        failedPaths.add(source.path)
                        failedPaths.addAll(request.sources.drop(index + 1).map(OperationSource::path))
                        break
                    } catch (exception: ShellNotRunningException) {
                        failedPaths.add(source.path)
                        failedPaths.addAll(request.sources.drop(index + 1).map(OperationSource::path))
                        break
                    } catch (exception: SmbException) {
                        failedPaths.add(source.path)
                        failedPaths.addAll(request.sources.drop(index + 1).map(OperationSource::path))
                        break
                    }
                    if (failedPaths.isNotEmpty()) break
                    copiedSources.add(source)
                    itemsCompleted++
                    publishProgress()
                }

                checkCancellation()
                if (deleteMoveSources && request.move && failedPaths.isEmpty()) {
                    for (source in copiedSources.filterNot { it.path in movedWithoutCopy }) {
                        checkCancellation()
                        val deleted =
                            withContext(Dispatchers.IO) {
                                source.delete(applicationContext, request.rootExplorer)
                            }
                        if (!deleted) {
                            failedPaths.add(source.path)
                            break
                        }
                    }
                }
                publishProgress(finalUpdate = true)
                progressUpdates.close()
                progressJob.join()
                CopyOperationResult(failedPaths.toList())
            } finally {
                cancellationMonitor.cancelAndJoin()
                progressUpdates.close()
                progressJob.cancel()
                progressHandler.cancelled = true
            }
        }

    private suspend fun tryMoveWithoutCopy(
        source: HybridFileParcelable,
        target: HybridFile,
    ): Boolean {
        cancellationChecker.throwIfCancellationRequested()
        return withContext(Dispatchers.IO) {
            if (source.mode == OpenMode.FILE && target.mode == OpenMode.FILE) {
                val sourceFile = File(source.path)
                val targetFile = File(target.path)
                if (targetFile.exists()) return@withContext false
                val renamed = sourceFile.renameTo(targetFile)
                return@withContext renamed && !sourceFile.exists() && targetFile.exists()
            }

            if (source.mode != target.mode) return@withContext false
            val storage: CloudStorage =
                when (source.mode) {
                    OpenMode.DROPBOX,
                    OpenMode.BOX,
                    OpenMode.GDRIVE,
                    OpenMode.ONEDRIVE,
                    -> DataUtils.getInstance().getAccount(source.mode)
                    else -> return@withContext false
                }
            try {
                storage.move(
                    CloudUtil.stripPath(source.mode, source.path),
                    CloudUtil.stripPath(target.mode, target.path),
                )
                !source.exists(applicationContext) && target.exists(applicationContext)
            } catch (exception: RuntimeException) {
                false
            }
        }
    }

    private suspend fun resolveConflict(
        target: HybridFile,
        conflictSetting: ConflictSetting,
    ): HybridFile? {
        if (!withContext(Dispatchers.IO) { target.exists() }) return target
        return when (conflictSetting) {
            ConflictSetting.ASK -> error("Copy conflicts must be resolved before scheduling work.")
            ConflictSetting.SKIP -> null
            ConflictSetting.OVERWRITE -> target
            ConflictSetting.RENAME -> {
                val renamed = FilenameHelper.increment(target)
                HybridFile(renamed.mode, renamed.path)
            }
        }
    }

    private fun toHybridFileParcelable(source: OperationSource): HybridFileParcelable =
        HybridFileParcelable(
            source.path,
            null,
            source.lastModified,
            source.size,
            source.isDirectory,
        ).apply {
            mode = source.openMode
            name = source.name
        }

    companion object {
        private const val CANCELLATION_POLL_MILLIS = 250L

        @JvmStatic
        fun runLegacy(
            context: Context,
            request: CopyRequest,
            progressCallback: LegacyCopyProgressCallback,
            cancellationCallback: LegacyCopyCancellationCallback,
            onLowMemory: Runnable = Runnable {},
        ): CopyOperationResult {
            val reporter =
                object : OperationProgressReporter {
                    override suspend fun report(
                        progress: OperationProgress,
                        finalUpdate: Boolean,
                    ) {
                        progressCallback.onProgress(progress)
                    }

                    override suspend fun markStalled() = Unit

                    override suspend fun markResumed() = Unit

                    override fun stopMonitoring() = Unit
                }
            val cancellationChecker =
                object : OperationCancellationChecker {
                    override suspend fun isCancellationRequested(): Boolean = cancellationCallback.isCancellationRequested()

                    override suspend fun throwIfCancellationRequested() {
                        if (isCancellationRequested()) {
                            throw CancellationException("Copy operation was cancelled.")
                        }
                    }
                }
            return kotlinx.coroutines.runBlocking {
                CopyOperationRunner(
                    context,
                    reporter,
                    cancellationChecker,
                    onLowMemory = onLowMemory::run,
                    deleteMoveSources = false,
                ).run(request)
            }
        }
    }
}

fun interface LegacyCopyProgressCallback {
    fun onProgress(progress: OperationProgress)
}

fun interface LegacyCopyCancellationCallback {
    fun isCancellationRequested(): Boolean
}

data class CopyOperationResult(
    val failedSourcePaths: List<String>,
)

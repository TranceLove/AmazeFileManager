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
import android.os.SystemClock
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.fileoperations.utils.UpdatePosition
import com.amaze.filemanager.filesystem.compressed.CompressedHelper
import com.amaze.filemanager.filesystem.compressed.extractcontents.Extractor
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

fun interface LegacyExtractProgressCallback {
    fun onProgress(progress: OperationProgress)
}

fun interface LegacyExtractCancellationCallback {
    fun isCancellationRequested(): Boolean
}

class ExtractOperationRunner(
    context: Context,
    private val progressReporter: OperationProgressReporter,
    private val cancellationChecker: OperationCancellationChecker,
    private val extractorFactory: (
        Context,
        File,
        String,
        Extractor.OnUpdate,
        UpdatePosition,
    ) -> Extractor? = CompressedHelper::getExtractorInstance,
    private val cancellationPollMillis: Long = CANCELLATION_POLL_MILLIS,
) {
    private val applicationContext = context.applicationContext

    suspend fun run(
        request: ExtractRequest,
        credential: CharArray? = null,
        useLegacyPasswordCache: Boolean = false,
    ): ExtractOperationResult? =
        coroutineScope {
            request.validate()
            require(cancellationPollMillis > 0) { "Cancellation polling interval must be positive." }
            cancellationChecker.throwIfCancellationRequested()

            val cancellationRequested = AtomicBoolean(false)
            val workerJob = currentCoroutineContext()[Job]
            val cancellationMonitor =
                launch {
                    while (isActive) {
                        if (cancellationChecker.isCancellationRequested()) {
                            cancellationRequested.set(true)
                            break
                        }
                        delay(cancellationPollMillis)
                    }
                }
            cancellationMonitor.invokeOnCompletion { cancellationRequested.set(true) }

            val progressUpdates = Channel<Pair<OperationProgress, Boolean>>(Channel.CONFLATED)
            val progressJob =
                launch {
                    for ((progress, isFinal) in progressUpdates) {
                        progressReporter.report(progress, finalUpdate = isFinal)
                    }
                }

            var bytesTotal = File(request.archivePath).length()
            var bytesCompleted = 0L
            var itemsCompleted = 0L
            val itemsTotal = if (request.selectedEntries.isEmpty()) 1L else null
            var currentItem: String? = null
            var hasStarted = false
            var hasFinished = false

            fun publishProgress(finalUpdate: Boolean = false) {
                check(
                    progressUpdates.trySend(
                        OperationProgress(
                            itemsTotal = itemsTotal,
                            itemsCompleted = itemsCompleted,
                            bytesTotal = bytesTotal,
                            bytesCompleted = bytesCompleted,
                            currentItem = currentItem,
                        ) to finalUpdate,
                    ).isSuccess,
                ) { "Unable to report extraction progress." }
            }

            try {
                val archiveFile = File(request.archivePath)
                val listener =
                    object : Extractor.OnUpdate {
                        override fun onStart(
                            totalBytes: Long,
                            firstEntryName: String,
                        ) {
                            hasStarted = true
                            bytesTotal = totalBytes
                            currentItem = firstEntryName
                            publishProgress()
                        }

                        override fun onUpdate(entryPath: String) {
                            currentItem = entryPath
                            if (request.selectedEntries.isNotEmpty()) {
                                itemsCompleted++
                            }
                            publishProgress()
                        }

                        override fun onFinish() {
                            hasFinished = true
                            if (isCancelled()) return
                            if (request.selectedEntries.isEmpty()) {
                                itemsCompleted = 1
                            }
                            publishProgress(finalUpdate = true)
                        }

                        override fun isCancelled(): Boolean = cancellationRequested.get() || workerJob?.isActive == false
                    }
                val updatePosition =
                    UpdatePosition { bytes ->
                        bytesCompleted += bytes
                        publishProgress()
                    }
                val extractor =
                    extractorFactory(
                        applicationContext,
                        archiveFile,
                        request.outputDirectory,
                        listener,
                        updatePosition,
                    ) ?: return@coroutineScope null

                if (!useLegacyPasswordCache) {
                    extractor.setOperationPassword(credential)
                }
                withContext(Dispatchers.IO) {
                    if (request.selectedEntries.isEmpty()) {
                        extractor.extractEverything()
                    } else {
                        extractor.extractFiles(request.selectedEntries.toTypedArray())
                    }
                }
                cancellationChecker.throwIfCancellationRequested()
                if (!hasStarted && !hasFinished) {
                    itemsCompleted = 1
                    publishProgress(finalUpdate = true)
                }
                progressUpdates.close()
                progressJob.join()
                ExtractOperationResult(extractor.invalidArchiveEntries.toList())
            } finally {
                cancellationMonitor.cancelAndJoin()
                progressUpdates.close()
                progressJob.cancel()
            }
        }

    companion object {
        private const val CANCELLATION_POLL_MILLIS = 250L
        private const val LEGACY_REPORT_INTERVAL_MILLIS = 1_000L

        @JvmStatic
        @Throws(IOException::class)
        fun runLegacy(
            context: Context,
            request: ExtractRequest,
            progressCallback: LegacyExtractProgressCallback,
            cancellationCallback: LegacyExtractCancellationCallback,
        ): ExtractOperationResult? {
            var lastReportedAt = 0L
            var hasReported = false
            val reporter =
                object : OperationProgressReporter {
                    override suspend fun report(
                        progress: OperationProgress,
                        finalUpdate: Boolean,
                    ) {
                        val now = SystemClock.elapsedRealtime()
                        if (
                            finalUpdate ||
                            !hasReported ||
                            now - lastReportedAt >= LEGACY_REPORT_INTERVAL_MILLIS
                        ) {
                            progressCallback.onProgress(progress)
                            lastReportedAt = now
                            hasReported = true
                        }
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
                            throw CancellationException("Archive extraction was cancelled.")
                        }
                    }
                }
            return runBlocking {
                ExtractOperationRunner(context, reporter, cancellationChecker)
                    .run(request, useLegacyPasswordCache = true)
            }
        }
    }
}

data class ExtractOperationResult(
    val invalidArchiveEntries: List<String>,
)

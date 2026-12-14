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
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.filesystem.HybridFile
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.filesystem.files.CryptOperationCallbacks
import com.amaze.filemanager.filesystem.files.CryptUtil
import com.amaze.filemanager.filesystem.files.FileUtils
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
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CryptOperationRunner(
    context: Context,
    private val progressReporter: OperationProgressReporter,
    private val cancellationChecker: OperationCancellationChecker,
    private val cancellationPollMillis: Long = CANCELLATION_POLL_MILLIS,
) {
    private val applicationContext = context.applicationContext

    suspend fun encrypt(
        request: EncryptRequest,
        credential: CharArray,
    ): CryptOperationResult {
        try {
            request.validate()
            return run(request.source, request.targetPath, credential) {
                    source,
                    failedOps,
                    callbacks,
                    secret,
                ->
                CryptUtil(
                    applicationContext,
                    source,
                    failedOps,
                    request.targetPath,
                    request.aesCryptMode,
                    secret,
                    callbacks,
                )
            }
        } finally {
            credential.fill('\u0000')
        }
    }

    suspend fun decrypt(
        request: DecryptRequest,
        credential: CharArray,
    ): CryptOperationResult {
        try {
            request.validate()
            return run(request.source, request.targetPath, credential) {
                    source,
                    failedOps,
                    callbacks,
                    secret,
                ->
                CryptUtil(
                    applicationContext,
                    source,
                    request.targetPath,
                    request.openMode,
                    failedOps,
                    secret,
                    callbacks,
                )
            }
        } finally {
            credential.fill('\u0000')
        }
    }

    private suspend fun run(
        operationSource: OperationSource?,
        targetPath: String,
        credential: CharArray,
        perform: (
            HybridFileParcelable,
            ArrayList<HybridFile>,
            CryptOperationCallbacks,
            CharArray,
        ) -> Unit,
    ): CryptOperationResult =
        coroutineScope {
            try {
                requireNotNull(operationSource) { "Crypto source details are required." }
                operationSource.validate()
                require(targetPath.isNotBlank()) { "A crypto target path is required." }
                require(cancellationPollMillis > 0) { "Cancellation polling interval must be positive." }
                cancellationChecker.throwIfCancellationRequested()

                val source = operationSource.toHybridFileParcelable()
                val bytesTotal =
                    withContext(Dispatchers.IO) {
                        FileUtils.getTotalBytes(arrayListOf(source), applicationContext)
                    }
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
                val bytesCompleted = AtomicLong(0L)
                val currentItem = AtomicReference<String?>(operationSource.name)
                val failedOps = ArrayList<HybridFile>()

                fun publishProgress(
                    itemsCompleted: Long = 0L,
                    finalUpdate: Boolean = false,
                ) {
                    check(
                        progressUpdates.trySend(
                            OperationProgress(
                                itemsTotal = 1L,
                                itemsCompleted = itemsCompleted,
                                bytesTotal = bytesTotal,
                                bytesCompleted = bytesCompleted.get(),
                                currentItem = currentItem.get(),
                            ) to finalUpdate,
                        ).isSuccess,
                    ) { "Unable to report crypto progress." }
                }

                val callbacks =
                    object : CryptOperationCallbacks {
                        override fun isCancellationRequested(): Boolean = cancellationRequested.get() || workerJob?.isActive == false

                        override fun onFileStarted(name: String) {
                            currentItem.set(name)
                            publishProgress()
                        }

                        override fun onBytesProcessed(bytes: Long) {
                            bytesCompleted.addAndGet(bytes)
                            publishProgress()
                        }
                    }

                try {
                    withContext(Dispatchers.IO) {
                        perform(source, failedOps, callbacks, credential)
                    }
                    cancellationChecker.throwIfCancellationRequested()
                    publishProgress(itemsCompleted = 1L, finalUpdate = true)
                    progressUpdates.close()
                    progressJob.join()
                    CryptOperationResult(failedOps.map(HybridFile::getPath))
                } finally {
                    cancellationMonitor.cancelAndJoin()
                    progressUpdates.close()
                    progressJob.cancel()
                }
            } finally {
                credential.fill('\u0000')
            }
        }

    private fun OperationSource.toHybridFileParcelable(): HybridFileParcelable =
        HybridFileParcelable(path, null, lastModified, size, isDirectory).apply {
            mode = openMode
            name = this@toHybridFileParcelable.name
        }

    companion object {
        private const val CANCELLATION_POLL_MILLIS = 250L

        @JvmStatic
        @Throws(GeneralSecurityException::class, IOException::class)
        fun runLegacy(
            context: Context,
            request: EncryptRequest,
            credential: CharArray,
            progressCallback: LegacyCryptProgressCallback,
            cancellationCallback: LegacyCryptCancellationCallback,
        ): CryptOperationResult =
            runBlocking {
                createLegacyRunner(context, progressCallback, cancellationCallback)
                    .encrypt(request, credential)
                    .also { result -> result.failedSourcePaths.forEach(progressCallback::onFailedSource) }
            }

        @JvmStatic
        @Throws(GeneralSecurityException::class, IOException::class)
        fun runLegacy(
            context: Context,
            request: DecryptRequest,
            credential: CharArray,
            progressCallback: LegacyCryptProgressCallback,
            cancellationCallback: LegacyCryptCancellationCallback,
        ): CryptOperationResult =
            runBlocking {
                createLegacyRunner(context, progressCallback, cancellationCallback)
                    .decrypt(request, credential)
                    .also { result -> result.failedSourcePaths.forEach(progressCallback::onFailedSource) }
            }

        private fun createLegacyRunner(
            context: Context,
            progressCallback: LegacyCryptProgressCallback,
            cancellationCallback: LegacyCryptCancellationCallback,
        ): CryptOperationRunner {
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
                            throw CancellationException("Crypto operation was cancelled.")
                        }
                    }
                }
            return CryptOperationRunner(context, reporter, cancellationChecker)
        }
    }
}

interface LegacyCryptProgressCallback {
    fun onProgress(progress: OperationProgress)

    fun onFailedSource(path: String)
}

fun interface LegacyCryptCancellationCallback {
    fun isCancellationRequested(): Boolean
}

data class CryptOperationResult(
    val failedSourcePaths: List<String>,
)

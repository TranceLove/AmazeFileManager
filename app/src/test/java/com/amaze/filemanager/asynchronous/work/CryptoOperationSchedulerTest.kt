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

import androidx.work.OneTimeWorkRequest
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.utils.security.OperationCredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class CryptoOperationSchedulerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @Test
    fun enqueueStoresCredentialSeparatelyAndPassesOnlyOperationId(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentialStore = InMemoryCredentialStore()
            var enqueuedName: String? = null
            var enqueuedWork: OneTimeWorkRequest? = null
            val scheduler =
                CryptoOperationScheduler(repository, credentialStore) { name, work ->
                    enqueuedName = name
                    enqueuedWork = work
                }
            val directory = File(context.cacheDir, "crypto-scheduler-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "plain.txt").apply { writeText("test content") }
            val credential = "not-in-work-data".toCharArray()
            try {
                val operationId =
                    scheduler.enqueueEncrypt(
                        encryptRequest(source, File(directory, "output.aes")),
                        credential,
                        source.name,
                    )

                val request = repository.loadRequest(operationId) as EncryptRequest
                val workerData =
                    enqueuedWork?.workSpec?.input
                        ?: workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId)
                val storedCredential = requireNotNull(credentialStore.read(operationId))
                try {
                    assertEquals(OperationState.QUEUED, repository.getOperation(operationId)?.state)
                    assertNotNull(repository.getOperation(operationId)?.workId)
                    assertEquals(CryptoOperationScheduler.uniqueWorkName(operationId), enqueuedName)
                    assertEquals(operationId, request.credentialReference)
                    assertEquals(setOf(CryptWorker.INPUT_OPERATION_ID), workerData.keyValueMap.keys)
                    assertFalse(request.toString().contains("not-in-work-data"))
                    assertArrayEquals("not-in-work-data".toCharArray(), storedCredential)
                    assertArrayEquals(CharArray(credential.size), credential)
                } finally {
                    storedCredential.fill('\u0000')
                }
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun coroutineCancellationStillDeletesStoredCredentialAndFinishesOperation(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = InMemoryCredentialStore()
            var operationId: String? = null
            val cancellingStore =
                object : OperationCredentialStore by credentials {
                    override suspend fun store(
                        id: String,
                        credential: CharArray,
                    ) {
                        operationId = id
                        credentials.store(id, credential)
                        currentCoroutineContext().cancel()
                        yield()
                    }

                    override suspend fun delete(operationId: String) {
                        yield()
                        credentials.delete(operationId)
                    }
                }
            val scheduler = CryptoOperationScheduler(repository, cancellingStore) { _, _ -> error("Unexpected enqueue") }
            val source = File(context.cacheDir, "source.txt")
            val password = "password".toCharArray()
            val job =
                launch {
                    scheduler.enqueueEncrypt(
                        encryptRequest(source, File(context.cacheDir, "output.aes")),
                        password,
                        source.name,
                    )
                }
            job.join()

            val id = requireNotNull(operationId)
            assertEquals(OperationState.FAILED, repository.getOperation(id)?.state)
            assertEquals(null, credentials.read(id))
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun asynchronousEnqueueFailureDeletesCredentialAndFinishesOperation(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = InMemoryCredentialStore()
            val started = CompletableDeferred<String>()
            val result = CompletableDeferred<Unit>()
            val scheduler =
                CryptoOperationScheduler(repository, credentials) { _, work ->
                    started.complete(requireNotNull(work.workSpec.input.getString(CryptWorker.INPUT_OPERATION_ID)))
                    result.await()
                }
            val source = File(context.cacheDir, "source.txt")
            val password = "password".toCharArray()

            supervisorScope {
                val enqueue =
                    async {
                        scheduler.enqueueEncrypt(
                            encryptRequest(source, File(context.cacheDir, "output.aes")),
                            password,
                            source.name,
                        )
                    }
                val operationId = started.await()
                assertEquals(OperationState.QUEUED, repository.getOperation(operationId)?.state)
                val storedCredential = requireNotNull(credentials.read(operationId))
                storedCredential.fill('\u0000')
                assertFalse(enqueue.isCompleted)
                result.completeExceptionally(IllegalStateException("enqueue failed"))
                assertTrue(runCatching { enqueue.await() }.isFailure)
                val operation = repository.getOperation(operationId)
                assertEquals(OperationState.FAILED, operation?.state)
                assertEquals("crypto_enqueue_failed", operation?.failureCode)
                assertEquals(null, credentials.read(operationId))
                assertArrayEquals(CharArray(password.size), password)
            }
        }

    private fun encryptRequest(
        source: File,
        target: File,
    ) = EncryptRequest(
        sourcePath = source.absolutePath,
        targetPath = target.absolutePath,
        openMode = OpenMode.FILE,
        aesCryptMode = true,
        credentialReference = "unassigned",
        source =
            OperationSource(
                path = source.absolutePath,
                openMode = OpenMode.FILE,
                name = source.name,
                size = source.length(),
                lastModified = source.lastModified(),
                isDirectory = source.isDirectory,
            ),
    )

    private class InMemoryCredentialStore : OperationCredentialStore {
        private val values = mutableMapOf<String, CharArray>()

        override suspend fun store(
            operationId: String,
            credential: CharArray,
        ) {
            values[operationId] = credential.copyOf()
        }

        override suspend fun read(operationId: String): CharArray? = values[operationId]?.copyOf()

        override suspend fun delete(operationId: String) {
            values.remove(operationId)?.fill('\u0000')
        }
    }
}

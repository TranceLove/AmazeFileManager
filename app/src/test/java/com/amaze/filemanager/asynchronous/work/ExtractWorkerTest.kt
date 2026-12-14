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

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.filesystem.FileUtil
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialUnavailableException
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class ExtractWorkerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @After
    fun resetCredentialStoreFactory() {
        OperationCredentialStoreFactory.factory = { KeystoreOperationCredentialStore(it) }
    }

    @Test
    fun passwordAttemptsAreSeparateAndCredentialsAreDeleted(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "extract-worker-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "plain.txt").apply { writeText("archive content") }
            val archive = File(directory, "archive.zip")
            val password = "archive-password".toCharArray()
            try {
                ZipFile(archive, password).addFile(
                    source,
                    ZipParameters().apply {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                    },
                )
                val request = ExtractRequest(archive.absolutePath, listOf(source.name), File(directory, "out").absolutePath, true)
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, credentials) { name, scheduled ->
                        work = scheduled
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                            .result.get()
                    }

                suspend fun attempt(
                    secret: CharArray?,
                    retryOf: String? = null,
                ): Pair<String, WorkInfo.State> {
                    val id =
                        if (retryOf == null) {
                            scheduler.enqueue(request, secret, archive.name)
                        } else {
                            scheduler.retry(retryOf, requireNotNull(secret))
                        }
                    assertEquals(setOf(ExtractWorker.INPUT_OPERATION_ID), work.workSpec.input.keyValueMap.keys)
                    val saved = repository.loadRequest(id) as ExtractRequest
                    assertFalse(saved.toString().contains("archive-password"))
                    assertEquals(request.archivePath, saved.archivePath)
                    assertEquals(request.selectedEntries, saved.selectedEntries)
                    assertEquals(request.outputDirectory, saved.outputDirectory)
                    assertEquals(request.overwriteExisting, saved.overwriteExisting)
                    val manager = workManagerTestRule.workManager
                    await().atMost(30, TimeUnit.SECONDS).until {
                        manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                    }
                    return id to requireNotNull(manager.getWorkInfoById(work.id).get()).state
                }

                val (firstId, first) = attempt(null)
                assertEquals(WorkInfo.State.FAILED, first)
                assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(firstId)?.failureCode)
                val wrongPassword = "incorrect".toCharArray()
                val (secondId, second) = attempt(wrongPassword, firstId)
                assertEquals(WorkInfo.State.FAILED, second)
                assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(secondId)?.failureCode)
                assertArrayEquals(CharArray(wrongPassword.size), wrongPassword)
                val suppliedPassword = password.copyOf()
                val (thirdId, third) = attempt(suppliedPassword, secondId)
                assertEquals(WorkInfo.State.SUCCEEDED, third)
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(thirdId)?.state)
                assertEquals("archive content", File(request.outputDirectory, source.name).readText())
                assertArrayEquals(CharArray(suppliedPassword.size), suppliedPassword)
                assertTrue(credentials.values.isEmpty())
                assertEquals(3, setOf(firstId, secondId, thirdId).size)
            } finally {
                password.fill('\u0000')
                directory.deleteRecursively()
            }
        }

    @Test
    fun cancellationDuringCredentialStorageDoesNotEnqueueOrRetainCredential(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            val cancellingStore =
                object : OperationCredentialStore by credentials {
                    override suspend fun store(
                        operationId: String,
                        credential: CharArray,
                    ) {
                        assertTrue(repository.requestCancellation(operationId))
                        credentials.store(operationId, credential)
                    }
                }
            var enqueued = false
            val scheduler = ExtractOperationScheduler(repository, cancellingStore) { _, _ -> enqueued = true }
            val password = "password".toCharArray()
            val id = scheduler.enqueue(ExtractRequest("/archive.zip", emptyList(), "/out", true), password, "archive")

            assertEquals(OperationState.CANCELLED, repository.getOperation(id)?.state)
            assertFalse(enqueued)
            assertTrue(credentials.values.isEmpty())
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun callerCancellationDoesNotOrphanAnEnqueuedWorker(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            val stored = CompletableDeferred<String>()
            val continueEnqueue = CompletableDeferred<Unit>()
            val delayedStore =
                object : OperationCredentialStore by credentials {
                    override suspend fun store(
                        operationId: String,
                        credential: CharArray,
                    ) {
                        credentials.store(operationId, credential)
                        stored.complete(operationId)
                        continueEnqueue.await()
                    }
                }
            var enqueued = false
            val scheduler = ExtractOperationScheduler(repository, delayedStore) { _, _ -> enqueued = true }
            val password = "password".toCharArray()
            val job =
                launch {
                    scheduler.enqueue(ExtractRequest("/archive.zip", emptyList(), "/out", true), password, "archive")
                }
            val id = stored.await()
            job.cancel()
            continueEnqueue.complete(Unit)
            job.join()

            assertTrue(enqueued)
            assertEquals(OperationState.QUEUED, repository.getOperation(id)?.state)
            val retained = requireNotNull(credentials.read(id))
            retained.fill('\u0000')
            credentials.delete(id)
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun enqueueFailureRemovesCredentialAndPersistsFailure(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            var operationId: String? = null
            val scheduler =
                ExtractOperationScheduler(repository, credentials) { _, work ->
                    operationId = work.workSpec.input.getString(ExtractWorker.INPUT_OPERATION_ID)
                    throw IllegalStateException("enqueue failed")
                }
            val password = "password".toCharArray()
            try {
                scheduler.enqueue(ExtractRequest("/archive.zip", emptyList(), "/out", true), password, "archive")
                fail("Expected enqueue failure")
            } catch (exception: IllegalStateException) {
                assertEquals("enqueue failed", exception.message)
            }

            assertEquals(OperationState.FAILED, repository.getOperation(requireNotNull(operationId))?.state)
            assertTrue(credentials.values.isEmpty())
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun retryRejectsNonPasswordFailuresAndClearsCredential(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            var enqueueCount = 0
            val scheduler = ExtractOperationScheduler(repository, credentials) { _, _ -> enqueueCount++ }
            val id =
                scheduler.enqueue(
                    ExtractRequest("/archive.zip", listOf("entry.txt"), "/out", true),
                    null,
                    "archive",
                )
            assertTrue(repository.finishOperation(id, OperationState.FAILED, failureCode = "extract_failed"))
            val password = "password".toCharArray()
            try {
                scheduler.retry(id, password)
                fail("Expected retry to reject a non-password failure")
            } catch (exception: IllegalArgumentException) {
                assertEquals("The operation is not awaiting an archive password.", exception.message)
            }

            assertEquals(1, enqueueCount)
            assertEquals(OperationState.FAILED, repository.getOperation(id)?.state)
            assertTrue(credentials.values.isEmpty())
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun corruptArchiveIsNotReportedAsPasswordRequired(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val archive = File(context.cacheDir, "corrupt-${System.nanoTime()}.zip").apply { writeText("not a zip") }
            try {
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, credentials) { name, scheduled ->
                        work = scheduled
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                            .result.get()
                    }
                val id =
                    scheduler.enqueue(
                        ExtractRequest(archive.absolutePath, emptyList(), context.cacheDir.absolutePath, true),
                        null,
                        archive.name,
                    )
                val manager = workManagerTestRule.workManager
                await().atMost(30, TimeUnit.SECONDS).until {
                    manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                }
                assertEquals(WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                assertEquals(OperationState.FAILED, repository.getOperation(id)?.state)
                assertNotEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(id)?.failureCode)
            } finally {
                archive.delete()
            }
        }

    @Test
    fun unavailableOutputStreamFinishesWorkerAsFailed(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "extract-output-failure-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "archive.zip")
            try {
                ZipOutputStream(FileOutputStream(archive)).use {
                    it.putNextEntry(ZipEntry("entry.txt"))
                    it.write("content".toByteArray())
                    it.closeEntry()
                }
                mockkStatic(FileUtil::class)
                every { FileUtil.getOutputStream(any(), any()) } returns null
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, credentials) { name, scheduled ->
                        work = scheduled
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                            .result.get()
                    }
                val id =
                    scheduler.enqueue(
                        ExtractRequest(archive.absolutePath, emptyList(), directory.absolutePath, true),
                        null,
                        archive.name,
                    )
                val manager = workManagerTestRule.workManager
                await().atMost(30, TimeUnit.SECONDS).until {
                    manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                }
                assertEquals(WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                assertEquals(OperationState.FAILED, repository.getOperation(id)?.state)
                assertNotEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(id)?.failureCode)
                assertFalse(File(directory, "entry.txt").exists())
            } finally {
                unmockkStatic(FileUtil::class)
                directory.deleteRecursively()
            }
        }

    @Test
    fun unavailableCredentialsFailWithoutRequestingArchivePassword(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            for (throwOnRead in listOf(false, true)) {
                val credentials = MemoryCredentialStore()
                val unavailableStore =
                    object : OperationCredentialStore by credentials {
                        override suspend fun read(operationId: String): CharArray? {
                            if (throwOnRead) throw OperationCredentialUnavailableException("Unavailable")
                            return null
                        }
                    }
                OperationCredentialStoreFactory.factory = { unavailableStore }
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, unavailableStore) { name, scheduled ->
                        work = scheduled
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                            .result.get()
                    }
                val id =
                    scheduler.enqueue(
                        ExtractRequest("/archive.zip", emptyList(), context.cacheDir.absolutePath, true),
                        "password".toCharArray(),
                        "archive.zip",
                    )
                val manager = workManagerTestRule.workManager
                await().atMost(30, TimeUnit.SECONDS).until {
                    manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                }
                assertEquals(WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                assertEquals(OperationState.FAILED, repository.getOperation(id)?.state)
                assertNotEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(id)?.failureCode)
                assertTrue(credentials.values.isEmpty())
            }
        }

    private class MemoryCredentialStore : OperationCredentialStore {
        val values = java.util.concurrent.ConcurrentHashMap<String, CharArray>()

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

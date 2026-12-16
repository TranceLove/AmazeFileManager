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
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.filesystem.FileUtil
import com.amaze.filemanager.filesystem.compressed.CompressedHelper
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialUnavailableException
import com.github.junrar.exception.UnsupportedRarVersionException
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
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
    fun encryptedSevenZipRetriesWrongPasswordWithNewWorker(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "extract-sevenzip-${System.nanoTime()}").apply { mkdirs() }
            try {
                for (fixture in listOf("test-archive-encrypted.7z", "test-archive-encrypted-list.7z")) {
                    val archive = File(directory, fixture)
                    requireNotNull(javaClass.getResourceAsStream("/$fixture")).use { input ->
                        archive.outputStream().use { output -> input.copyTo(output) }
                    }
                    val output = File(directory, "$fixture-output")
                    val request = ExtractRequest(archive.absolutePath, emptyList(), output.absolutePath, true)
                    lateinit var work: OneTimeWorkRequest
                    val scheduler =
                        ExtractOperationScheduler(repository, credentials) { name, scheduled ->
                            work = scheduled
                            workManagerTestRule.workManager
                                .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                                .result.get()
                        }

                    suspend fun attempt(
                        previous: String?,
                        password: CharArray?,
                    ): String {
                        val id =
                            if (previous == null) {
                                scheduler.enqueue(request, password, fixture)
                            } else {
                                scheduler.retry(previous, requireNotNull(password))
                            }
                        await().atMost(30, TimeUnit.SECONDS).until {
                            workManagerTestRule.workManager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                        }
                        return id
                    }

                    val unverified = attempt(null, "incorrect".toCharArray())
                    assertEquals(OperationState.FAILED, repository.getOperation(unverified)?.state)
                    assertNotEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(unverified)?.failureCode)
                    val first = attempt(null, null)
                    assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(first)?.failureCode)
                    val second = attempt(first, "incorrect".toCharArray())
                    assertTrue((repository.loadRequest(second) as ExtractRequest).retryingAfterPasswordFailure)
                    assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(second)?.failureCode)
                    val third = attempt(second, "123456".toCharArray())
                    assertEquals(OperationState.SUCCEEDED, repository.getOperation(third)?.state)
                    assertTrue(File(output, "test-archive/1/8").isFile)
                    assertTrue(credentials.values.isEmpty())
                }
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun fullExtractionLaunchPreservesDefaultAndCustomDestinations(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val directory = File(context.cacheDir, "extract-launch-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "Example.zip")
            val custom = File(directory, "custom").apply { mkdirs() }
            try {
                ZipOutputStream(FileOutputStream(archive)).use {
                    it.putNextEntry(ZipEntry("entry.txt"))
                    it.write("content".toByteArray())
                    it.closeEntry()
                }
                val decompressor = requireNotNull(CompressedHelper.getCompressorInstance(context, archive))
                decompressor.decompress(archive.absolutePath)
                await().atMost(30, TimeUnit.SECONDS).until {
                    repository.observeProcessOperations(0).firstOrError().blockingGet().any {
                        it.displayName == archive.name && it.state == OperationState.SUCCEEDED
                    }
                }
                assertEquals("content", File(directory, "example/entry.txt").readText())

                decompressor.decompress(custom.absolutePath + File.separator)
                await().atMost(30, TimeUnit.SECONDS).until {
                    repository.observeProcessOperations(0).firstOrError().blockingGet().count {
                        it.displayName == archive.name && it.state == OperationState.SUCCEEDED
                    } == 2
                }
                assertEquals("content", File(custom, "example/entry.txt").readText())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun selectedEntryExtractionOnlyWritesRequestedEntries(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val directory = File(context.cacheDir, "extract-selected-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "selected.zip")
            try {
                ZipOutputStream(FileOutputStream(archive)).use { zip ->
                    listOf("selected.txt", "not-selected.txt").forEach { name ->
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(name.toByteArray())
                        zip.closeEntry()
                    }
                }
                val output = File(directory, "output")
                val request = ExtractRequest(archive.absolutePath, listOf("selected.txt"), output.absolutePath, true)
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, MemoryCredentialStore()) { name, scheduled ->
                        work = scheduled
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                            .result.get()
                    }

                val id = scheduler.enqueue(request, null, archive.name)
                await().atMost(30, TimeUnit.SECONDS).until {
                    workManagerTestRule.workManager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                }

                assertEquals(OperationState.SUCCEEDED, repository.getOperation(id)?.state)
                assertTrue(File(output, "selected.txt").isFile)
                assertFalse(File(output, "not-selected.txt").exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun duplicateWorkerAfterCompletionDoesNotExtractAgain(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val directory = File(context.cacheDir, "extract-duplicate-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "archive.zip")
            try {
                ZipOutputStream(FileOutputStream(archive)).use { zip ->
                    zip.putNextEntry(ZipEntry("entry.txt"))
                    zip.write("original".toByteArray())
                    zip.closeEntry()
                }
                val request = ExtractRequest(archive.absolutePath, emptyList(), File(directory, "output").path, true)
                lateinit var scheduledWork: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, MemoryCredentialStore()) { name, work ->
                        scheduledWork = work
                        workManagerTestRule.workManager
                            .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work)
                            .result.get()
                    }
                val operationId = scheduler.enqueue(request, null, archive.name)
                await().atMost(30, TimeUnit.SECONDS).until {
                    workManagerTestRule.workManager.getWorkInfoById(scheduledWork.id).get()?.state?.isFinished == true
                }
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)

                val extractedFile = File(request.outputDirectory, "entry.txt")
                extractedFile.writeText("preserve completed output")
                val duplicate =
                    OneTimeWorkRequestBuilder<ExtractWorker>()
                        .setInputData(scheduledWork.workSpec.input)
                        .build()
                workManagerTestRule.workManager.enqueue(duplicate).result.get()
                await().atMost(30, TimeUnit.SECONDS).until {
                    workManagerTestRule.workManager.getWorkInfoById(duplicate.id).get()?.state?.isFinished == true
                }

                assertEquals("preserve completed output", extractedFile.readText())
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun restartedExtractionWaitsForPreviousAttemptAndPreservesPartialOutput(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "extract-recovery-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "archive.zip").apply { writeText("original archive") }
            val output = File(directory, "output").apply { mkdirs() }
            val partial = File(output, "entry.txt").apply { writeText("partial output") }
            val operationId = UUID.randomUUID().toString()
            val request = ExtractRequest(archive.path, emptyList(), output.path, true, operationId)
            val work =
                OneTimeWorkRequestBuilder<ExtractWorker>()
                    .setInputData(workDataOf(ExtractWorker.INPUT_OPERATION_ID to operationId))
                    .build()
            val release = CompletableDeferred<Unit>()
            try {
                repository.createOperation(request, archive.name, operationId)
                credentials.store(operationId, "secret".toCharArray())
                assertTrue(repository.attachWorkId(operationId, work.id.toString()))
                assertTrue(repository.claimQueuedOperation(operationId, work.id.toString()))
                val oldAttempt =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        OperationExecutionGuard.withOperation(operationId) { release.await() }
                    }
                val worker =
                    TestListenableWorkerBuilder<ExtractWorker>(context)
                        .setId(work.id)
                        .setInputData(workDataOf(ExtractWorker.INPUT_OPERATION_ID to operationId))
                        .build()
                val restarted = async(start = CoroutineStart.UNDISPATCHED) { worker.doWork() }
                try {
                    assertFalse(restarted.isCompleted)
                    assertEquals(OperationState.RUNNING, repository.getOperation(operationId)?.state)
                    assertTrue(credentials.values.containsKey(operationId))
                    assertEquals("partial output", partial.readText())
                } finally {
                    release.complete(Unit)
                    oldAttempt.join()
                }
                assertTrue(restarted.await() is ListenableWorker.Result.Failure)
                val operation = requireNotNull(repository.getOperation(operationId))
                assertEquals(OperationState.FAILED, operation.state)
                assertEquals(ExtractWorker.FAILURE_CODE_INTERRUPTED, operation.failureCode)
                assertEquals(context.getString(R.string.operation_interrupted), operation.failureSummary)
                assertFalse(credentials.values.containsKey(operationId))
                assertEquals("original archive", archive.readText())
                assertEquals("partial output", partial.readText())
                val notifications = context.getSystemService(android.app.NotificationManager::class.java)
                val posted = shadowOf(notifications).activeNotifications.single { it.id == operation.notificationId }
                assertEquals(
                    operation.failureSummary,
                    posted.notification.extras.getCharSequence(androidx.core.app.NotificationCompat.EXTRA_TEXT),
                )
            } finally {
                release.complete(Unit)
                credentials.delete(operationId)
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
                directory.deleteRecursively()
            }
        }

    @Test
    fun interruptedStalledExtractionReportsCredentialCleanupFailure(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            val failingStore =
                object : OperationCredentialStore by credentials {
                    override suspend fun delete(operationId: String) {
                        throw IllegalStateException("Credential cleanup failed")
                    }
                }
            OperationCredentialStoreFactory.factory = { failingStore }
            val operationId = UUID.randomUUID().toString()
            val work =
                OneTimeWorkRequestBuilder<ExtractWorker>()
                    .setInputData(workDataOf(ExtractWorker.INPUT_OPERATION_ID to operationId))
                    .build()
            try {
                repository.createOperation(
                    ExtractRequest("/archive.zip", emptyList(), "/output", true, operationId),
                    "archive.zip",
                    operationId,
                )
                credentials.store(operationId, "secret".toCharArray())
                assertTrue(repository.attachWorkId(operationId, work.id.toString()))
                assertTrue(repository.claimQueuedOperation(operationId, work.id.toString()))
                assertTrue(repository.markStalled(operationId))
                val manager = workManagerTestRule.workManager
                manager.enqueue(work).result.get()
                await().atMost(30, TimeUnit.SECONDS).until {
                    manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                }
                val operation = requireNotNull(repository.getOperation(operationId))
                assertEquals(WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                assertEquals(OperationState.FAILED, operation.state)
                assertEquals(ExtractWorker.FAILURE_CODE_INTERRUPTED, operation.failureCode)
                assertEquals(
                    context.getString(R.string.operation_interrupted_credential_cleanup_failed),
                    operation.failureSummary,
                )
                assertTrue(credentials.values.containsKey(operationId))
            } finally {
                credentials.delete(operationId)
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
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
    fun concurrentRetriesCreateOnlyOneNewAttempt(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            val enqueued = java.util.concurrent.CopyOnWriteArrayList<String>()
            val scheduler = ExtractOperationScheduler(repository, credentials) { name, _ -> enqueued.add(name) }
            val first = scheduler.enqueue(ExtractRequest("/archive.zip", listOf("entry"), "/out", true), null, "archive")
            assertTrue(repository.finishOperation(first, OperationState.FAILED, ExtractPasswordFailure.REQUIRED))
            val passwords = listOf("first".toCharArray(), "second".toCharArray())

            val attempts = passwords.map { password -> async { runCatching { scheduler.retry(first, password) } } }.awaitAll()

            val retryId = attempts.single { it.isSuccess }.getOrThrow()
            assertEquals(1, attempts.count { it.isFailure })
            assertEquals(2, enqueued.size)
            assertEquals(ExtractPasswordFailure.retriedWith(retryId), repository.getOperation(first)?.failureCode)
            passwords.forEach { assertArrayEquals(CharArray(it.size), it) }
            credentials.delete(retryId)
        }

    @Test
    fun dismissedPasswordFailureCannotBeRetried(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            var enqueueCount = 0
            val scheduler = ExtractOperationScheduler(repository, credentials) { _, _ -> enqueueCount++ }
            val first = scheduler.enqueue(ExtractRequest("/archive.zip", emptyList(), "/out", true), null, "archive")
            assertTrue(repository.finishOperation(first, OperationState.FAILED, ExtractPasswordFailure.REQUIRED))
            assertTrue(repository.dismissExtractPasswordFailure(first))
            assertFalse(repository.dismissExtractPasswordFailure(first))
            val password = "password".toCharArray()

            assertTrue(runCatching { scheduler.retry(first, password) }.isFailure)
            assertEquals(ExtractPasswordFailure.DISMISSED, repository.getOperation(first)?.failureCode)
            assertEquals(1, enqueueCount)
            assertArrayEquals(CharArray(password.size), password)
        }

    @Test
    fun failedRetryEnqueueRestoresPasswordPrompt(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val credentials = MemoryCredentialStore()
            var enqueueCount = 0
            val scheduler =
                ExtractOperationScheduler(repository, credentials) { _, _ ->
                    enqueueCount++
                    if (enqueueCount > 1) error("enqueue failed")
                }
            val first = scheduler.enqueue(ExtractRequest("/archive.zip", emptyList(), "/out", true), null, "archive")
            assertTrue(repository.finishOperation(first, OperationState.FAILED, ExtractPasswordFailure.REQUIRED))
            val password = "password".toCharArray()

            assertTrue(runCatching { scheduler.retry(first, password) }.isFailure)
            assertEquals(ExtractPasswordFailure.REQUIRED, repository.getOperation(first)?.failureCode)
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
                assertTrue(
                    repository.getOperation(id)?.failureSummary?.startsWith(
                        context.getString(R.string.error_bad_archive_without_info, archive.absolutePath)
                            .removeSuffix("."),
                    ) == true,
                )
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
                assertEquals(
                    context.getString(R.string.error_archive_cannot_extract, "entry.txt", directory.absolutePath),
                    repository.getOperation(id)?.failureSummary,
                )
                assertFalse(File(directory, "entry.txt").exists())
            } finally {
                unmockkStatic(FileUtil::class)
                directory.deleteRecursively()
            }
        }

    @Test
    fun unsupportedRarVersionRetainsActionableFailureMessage(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val directory = File(context.cacheDir, "extract-unsupported-${System.nanoTime()}").apply { mkdirs() }
            val archive = File(directory, "archive.rar").apply { writeText("archive") }
            try {
                mockkStatic(CompressedHelper::class)
                every { CompressedHelper.getExtractorInstance(any(), any(), any(), any(), any()) } throws
                    IOException(UnsupportedRarVersionException())
                lateinit var work: OneTimeWorkRequest
                val scheduler =
                    ExtractOperationScheduler(repository, MemoryCredentialStore()) { name, scheduled ->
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
                assertEquals(
                    context.getString(R.string.error_unsupported_rar_version, archive.absolutePath),
                    repository.getOperation(id)?.failureSummary,
                )
            } finally {
                unmockkStatic(CompressedHelper::class)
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

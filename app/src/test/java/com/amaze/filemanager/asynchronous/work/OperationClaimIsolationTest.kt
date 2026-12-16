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

import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialStore
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class OperationClaimIsolationTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @After
    fun resetCredentialStoreFactory() {
        OperationCredentialStoreFactory.factory = { KeystoreOperationCredentialStore(it) }
    }

    @Test
    fun duplicateWorkersCannotModifyClaimedOperations(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "claim-isolation-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("original") }
            val output = File(directory, "output")
            val sourceInfo =
                OperationSource(source.path, OpenMode.FILE, source.name, source.length(), source.lastModified(), false)
            val operationIds = mutableListOf<String>()
            try {
                for (cancelRequested in listOf(false, true)) {
                    for (workerClass in WORKER_CLASSES) {
                        val operationId = UUID.randomUUID().toString()
                        val request = requestFor(workerClass, operationId, source, sourceInfo, output)
                        repository.createOperation(request, source.name, operationId)
                        operationIds.add(operationId)
                        credentials.store(operationId, "secret".toCharArray())
                        val ownerWorkId = UUID.randomUUID().toString()
                        assertTrue(repository.attachWorkId(operationId, ownerWorkId))
                        assertTrue(repository.claimQueuedOperation(operationId, ownerWorkId))
                        if (cancelRequested) assertTrue(repository.requestCancellation(operationId))

                        val work =
                            OneTimeWorkRequest.Builder(workerClass)
                                .setInputData(workDataOf("operation_id" to operationId))
                                .build()
                        val manager = workManagerTestRule.workManager
                        manager.enqueue(work).result.get()
                        await().atMost(30, TimeUnit.SECONDS).until {
                            manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                        }

                        val label = "${workerClass.simpleName}, cancellation=$cancelRequested"
                        assertEquals(label, WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                        val operation = requireNotNull(repository.getOperation(operationId))
                        assertEquals(label, OperationState.RUNNING, operation.state)
                        assertEquals(label, cancelRequested, operation.cancellationRequested)
                        assertTrue(label, credentials.contains(operationId))
                        assertEquals(label, "original", source.readText())
                        assertFalse(label, output.exists())
                    }
                }
            } finally {
                operationIds.forEach { id ->
                    credentials.delete(id)
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(id),
                    )
                }
                directory.deleteRecursively()
            }
        }

    @Test
    fun duplicateWorkersCannotClaimQueuedOperationsAssignedToAnotherWorkId(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "queued-claim-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("original") }
            val output = File(directory, "output")
            val sourceInfo =
                OperationSource(source.path, OpenMode.FILE, source.name, source.length(), source.lastModified(), false)
            val operationIds = mutableListOf<String>()
            try {
                for (workerClass in WORKER_CLASSES) {
                    val operationId = UUID.randomUUID().toString()
                    repository.createOperation(requestFor(workerClass, operationId, source, sourceInfo, output), source.name, operationId)
                    operationIds.add(operationId)
                    credentials.store(operationId, "secret".toCharArray())
                    val ownerWorkId = UUID.randomUUID().toString()
                    assertTrue(repository.attachWorkId(operationId, ownerWorkId))
                    val duplicate =
                        OneTimeWorkRequest.Builder(workerClass)
                            .setInputData(workDataOf("operation_id" to operationId))
                            .build()
                    val manager = workManagerTestRule.workManager
                    manager.enqueue(duplicate).result.get()
                    await().atMost(30, TimeUnit.SECONDS).until {
                        manager.getWorkInfoById(duplicate.id).get()?.state?.isFinished == true
                    }

                    val label = workerClass.simpleName
                    assertEquals(label, WorkInfo.State.FAILED, manager.getWorkInfoById(duplicate.id).get()?.state)
                    assertEquals(label, OperationState.QUEUED, repository.getOperation(operationId)?.state)
                    assertTrue(label, credentials.contains(operationId))
                    assertEquals(label, "original", source.readText())
                    assertFalse(label, output.exists())
                    assertTrue(label, repository.claimQueuedOperation(operationId, ownerWorkId))
                }
            } finally {
                operationIds.forEach { id ->
                    credentials.delete(id)
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(id),
                    )
                }
                directory.deleteRecursively()
            }
        }

    @Test
    fun restartedExactWorkersFailSafelyWithoutReplayingOperations(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = File(context.cacheDir, "restart-isolation-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("original") }
            val output = File(directory, "output")
            val sourceInfo =
                OperationSource(source.path, OpenMode.FILE, source.name, source.length(), source.lastModified(), false)
            val operationIds = mutableListOf<String>()
            try {
                for (workerClass in WORKER_CLASSES) {
                    val operationId = UUID.randomUUID().toString()
                    repository.createOperation(requestFor(workerClass, operationId, source, sourceInfo, output), source.name, operationId)
                    operationIds.add(operationId)
                    credentials.store(operationId, "secret".toCharArray())
                    val work =
                        OneTimeWorkRequest.Builder(workerClass)
                            .setInputData(workDataOf("operation_id" to operationId))
                            .build()
                    assertTrue(repository.attachWorkId(operationId, work.id.toString()))
                    assertTrue(repository.claimQueuedOperation(operationId, work.id.toString()))
                    val manager = workManagerTestRule.workManager
                    manager.enqueue(work).result.get()
                    await().atMost(30, TimeUnit.SECONDS).until {
                        manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                    }

                    val label = workerClass.simpleName
                    assertEquals(label, WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                    val operation = requireNotNull(repository.getOperation(operationId))
                    assertEquals(label, OperationState.FAILED, operation.state)
                    assertTrue(label, operation.failureCode?.endsWith("interrupted") == true)
                    if (workerClass == CopyWorker::class.java || workerClass == ZipWorker::class.java) {
                        assertTrue(label, credentials.contains(operationId))
                    } else {
                        assertFalse(label, credentials.contains(operationId))
                    }
                    assertEquals(label, "original", source.readText())
                    assertFalse(label, output.exists())
                }
            } finally {
                operationIds.forEach { id ->
                    credentials.delete(id)
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(id),
                    )
                }
                directory.deleteRecursively()
            }
        }

    @Test
    fun workersCannotClaimOrFinishAnOperationOfAnotherType(): Unit =
        runBlocking {
            val app = workManagerTestRule.context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val credentials = MemoryCredentialStore()
            OperationCredentialStoreFactory.factory = { credentials }
            val otherWorkers = listOf(CopyWorker::class.java, EncryptWorker::class.java, ExtractWorker::class.java)
            for (workerClass in otherWorkers) {
                val operationId =
                    repository.createOperation(
                        ZipRequest(listOf("/test/source"), "/test/output.zip"),
                        "output.zip",
                    )
                try {
                    credentials.store(operationId, "secret".toCharArray())
                    val work =
                        OneTimeWorkRequest.Builder(workerClass)
                            .setInputData(workDataOf("operation_id" to operationId))
                            .build()
                    assertTrue(repository.attachWorkId(operationId, work.id.toString()))
                    val manager = workManagerTestRule.workManager
                    manager.enqueue(work).result.get()
                    await().atMost(30, TimeUnit.SECONDS).until {
                        manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
                    }
                    assertEquals(workerClass.simpleName, WorkInfo.State.FAILED, manager.getWorkInfoById(work.id).get()?.state)
                    assertEquals(workerClass.simpleName, OperationState.QUEUED, repository.getOperation(operationId)?.state)
                    assertTrue(workerClass.simpleName, credentials.contains(operationId))
                } finally {
                    credentials.delete(operationId)
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(operationId),
                    )
                }
            }
        }

    private fun requestFor(
        workerClass: Class<out ListenableWorker>,
        operationId: String,
        source: File,
        sourceInfo: OperationSource,
        output: File,
    ): OperationRequest =
        when (workerClass) {
            ZipWorker::class.java -> ZipRequest(listOf(source.path), output.path)
            ExtractWorker::class.java -> ExtractRequest(source.path, emptyList(), output.path, true)
            CopyWorker::class.java ->
                CopyRequest(
                    listOf(source.path),
                    output.path,
                    false,
                    OpenMode.FILE,
                    false,
                    ConflictSetting.OVERWRITE,
                    listOf(sourceInfo),
                )
            EncryptWorker::class.java -> EncryptRequest(source.path, output.path, OpenMode.FILE, true, operationId, sourceInfo)
            DecryptWorker::class.java -> DecryptRequest(source.path, output.path, OpenMode.FILE, operationId, sourceInfo)
            else -> error("Unexpected worker type")
        }

    private class MemoryCredentialStore : OperationCredentialStore {
        private val values = ConcurrentHashMap<String, CharArray>()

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

        fun contains(operationId: String): Boolean = values.containsKey(operationId)
    }

    private companion object {
        val WORKER_CLASSES =
            listOf(
                ZipWorker::class.java,
                CopyWorker::class.java,
                EncryptWorker::class.java,
                DecryptWorker::class.java,
                ExtractWorker::class.java,
            )
    }
}

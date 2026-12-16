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
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.utils.AESCrypt
import com.amaze.filemanager.utils.ProgressHandler
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialStore
import com.amaze.filemanager.utils.security.SecretKeygen
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class CryptWorkerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    private val context: Context
        get() = workManagerTestRule.context
    private val repository: OperationRepository
        get() = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
    private val credentials = InMemoryOperationCredentialStore()

    @After
    fun resetCredentialStoreFactory() {
        OperationCredentialStoreFactory.factory = { KeystoreOperationCredentialStore(it) }
    }

    @Test
    fun encryptionWorkerPersistsSuccessAndDeletesCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val source = File(directory, "plain.txt").apply { writeText("worker encrypted content") }
            val target = File(directory, "plain.txt.aes")
            val operationId = UUID.randomUUID().toString()
            val request = encryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildEncryptWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertTrue(target.isFile)
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun azeEncryptionPersistsAuthenticationMetadata(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val source = File(directory, "plain.txt").apply { writeText("aze encrypted content") }
            val target = File(directory, "plain.txt.aze")
            val operationId = UUID.randomUUID().toString()
            val request = encryptRequest(source, target, operationId).copy(aesCryptMode = false)
            val explorerDatabase = (context.applicationContext as AppConfig).explorerDatabase
            mockkObject(SecretKeygen)
            every { SecretKeygen.getSecretKey() } returns SecretKeySpec(ByteArray(16), "AES")
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildEncryptWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertEquals(
                    PASSWORD,
                    explorerDatabase.encryptedEntryDao()
                        .select(target.absolutePath)
                        .blockingGet()
                        .password.value,
                )
                assertFalse(credentials.contains(operationId))
            } finally {
                explorerDatabase.encryptedEntryDao().delete(target.absolutePath).blockingAwait()
                unmockkObject(SecretKeygen)
                directory.deleteRecursively()
            }
        }

    @Test
    fun decryptionWorkerRestoresFileAndDeletesCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val sourceContents = "worker decrypted content".toByteArray()
            val source = File(directory, "source.txt.aes")
            AESCrypt(PASSWORD).encrypt(
                `in` = ByteArrayInputStream(sourceContents),
                out = FileOutputStream(source),
                progressHandler = ProgressHandler(),
            )
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildDecryptWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertArrayEquals(sourceContents, File(target, "source.txt").readBytes())
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun wrongPasswordFailsAndDoesNotPersistCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val source = File(directory, "source.txt").apply { writeText("wrong password test") }
            val encrypted = File(directory, "source.txt.aes")
            AESCrypt(PASSWORD).encrypt(
                `in` = FileInputStream(source),
                out = FileOutputStream(encrypted),
                progressHandler = ProgressHandler(),
            )
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(encrypted, target, operationId)
            try {
                repository.createOperation(request, encrypted.name, operationId)
                credentials.store(operationId, WRONG_PASSWORD.toCharArray())

                val result = buildDecryptWorker(operationId).doWork()

                val operation = repository.getOperation(operationId)
                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.FAILED, operation?.state)
                assertEquals(
                    context.getString(com.amaze.filemanager.R.string.crypt_decryption_fail_password),
                    operation?.failureSummary,
                )
                assertFalse(operation?.failureSummary?.contains(WRONG_PASSWORD) == true)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun corruptEncryptedInputFailsAndDeletesCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val source = File(directory, "corrupt.txt.aes").apply { writeText("not encrypted data") }
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildDecryptWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.FAILED, repository.getOperation(operationId)?.state)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun destinationWriteFailureFailsAndDeletesCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val sourceContents = "destination failure test".toByteArray()
            val source = File(directory, "source.txt.aes")
            AESCrypt(PASSWORD).encrypt(
                `in` = ByteArrayInputStream(sourceContents),
                out = FileOutputStream(source),
                progressHandler = ProgressHandler(),
            )
            val target = File(directory, "not-a-directory").apply { writeText("block output") }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildDecryptWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.FAILED, repository.getOperation(operationId)?.state)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun missingCredentialFailsActionablyAndIsDeleted(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = { credentials }
            val directory = createTempDirectory()
            val source = File(directory, "source.txt.aes").apply { writeText("invalid aes input") }
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            repository.createOperation(request, source.name, operationId)
            credentials.store(operationId, PASSWORD.toCharArray())
            credentials.remove(operationId)

            val result = buildDecryptWorker(operationId).doWork()

            val operation = repository.getOperation(operationId)
            assertTrue(result is ListenableWorker.Result.Failure)
            assertEquals(OperationState.FAILED, operation?.state)
            assertTrue(operation?.failureSummary?.contains("Re-enter it") == true)
            directory.deleteRecursively()
        }

    @Test
    fun cancellationWithCredentialCleanupFailureIsReportedAsFailure(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = {
                object : OperationCredentialStore by credentials {
                    override suspend fun read(operationId: String): CharArray? {
                        assertTrue(repository.requestCancellation(operationId))
                        throw kotlinx.coroutines.CancellationException("Cancelled during credential access")
                    }

                    override suspend fun delete(operationId: String) {
                        throw IllegalStateException("Unable to remove the operation credential.")
                    }
                }
            }
            val directory = createTempDirectory()
            val source = File(directory, "source.txt.aes").apply { writeText("not read after cancellation") }
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())

                val result = buildDecryptWorker(operationId).doWork()

                val operation = repository.getOperation(operationId)
                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.FAILED, operation?.state)
                assertTrue(operation?.failureSummary?.isNotBlank() == true)
            } finally {
                credentials.delete(operationId)
                directory.deleteRecursively()
            }
        }

    @Test
    fun cancellationMarksOperationCancelledAndDeletesCredential(): Unit =
        runBlocking {
            OperationCredentialStoreFactory.factory = {
                object : OperationCredentialStore by credentials {
                    override suspend fun read(operationId: String): CharArray? {
                        assertTrue(repository.requestCancellation(operationId))
                        throw kotlinx.coroutines.CancellationException("Cancelled during credential access")
                    }
                }
            }
            val directory = createTempDirectory()
            val source = File(directory, "source.txt.aes").apply { writeText("not read after cancellation") }
            val target = File(directory, "output").apply { mkdirs() }
            val operationId = UUID.randomUUID().toString()
            val request = decryptRequest(source, target, operationId)
            try {
                repository.createOperation(request, source.name, operationId)
                credentials.store(operationId, PASSWORD.toCharArray())
                val error = runCatching { buildDecryptWorker(operationId).doWork() }.exceptionOrNull()

                assertTrue(error is kotlinx.coroutines.CancellationException)
                assertEquals(OperationState.CANCELLED, repository.getOperation(operationId)?.state)
                assertFalse(credentials.contains(operationId))
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun workerDataAndPersistedRequestContainNoPassword(): Unit =
        runBlocking {
            val directory = createTempDirectory()
            val source = File(directory, "plain.txt").apply { writeText("secret payload") }
            val operationId = UUID.randomUUID().toString()
            val request = encryptRequest(source, File(directory, "output.aes"), operationId)
            repository.createOperation(request, source.name, operationId)
            val workerData = workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId)

            assertEquals(setOf(CryptWorker.INPUT_OPERATION_ID), workerData.keyValueMap.keys)
            assertFalse(request.toString().contains(PASSWORD))
            assertEquals(request, repository.loadRequest(operationId))
            directory.deleteRecursively()
        }

    private suspend fun buildEncryptWorker(operationId: String): EncryptWorker {
        val worker =
            TestListenableWorkerBuilder<EncryptWorker>(context)
                .setInputData(workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId))
                .build()
        assertTrue(repository.attachWorkId(operationId, worker.id.toString()))
        return worker
    }

    private suspend fun buildDecryptWorker(operationId: String): DecryptWorker {
        val worker =
            TestListenableWorkerBuilder<DecryptWorker>(context)
                .setInputData(workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId))
                .build()
        assertTrue(repository.attachWorkId(operationId, worker.id.toString()))
        return worker
    }

    private fun encryptRequest(
        source: File,
        target: File,
        operationId: String,
    ) = EncryptRequest(
        sourcePath = source.absolutePath,
        targetPath = target.absolutePath,
        openMode = OpenMode.FILE,
        aesCryptMode = true,
        credentialReference = operationId,
        source = source.toOperationSource(),
    )

    private fun decryptRequest(
        source: File,
        target: File,
        operationId: String,
    ) = DecryptRequest(
        sourcePath = source.absolutePath,
        targetPath = target.absolutePath,
        openMode = OpenMode.FILE,
        credentialReference = operationId,
        source = source.toOperationSource(),
    )

    private fun File.toOperationSource() =
        OperationSource(
            path = absolutePath,
            openMode = OpenMode.FILE,
            name = name,
            size = length(),
            lastModified = lastModified(),
            isDirectory = isDirectory,
        )

    private fun createTempDirectory(): File =
        File(context.cacheDir, "crypto-worker-${System.nanoTime()}").apply {
            check(mkdirs()) { "Unable to create crypto worker test directory." }
        }

    private class InMemoryOperationCredentialStore : OperationCredentialStore {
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

        fun contains(operationId: String): Boolean = operationId in values

        fun remove(operationId: String) {
            values.remove(operationId)?.fill('\u0000')
        }
    }

    companion object {
        private const val PASSWORD = "worker-password"
        private const val WRONG_PASSWORD = "not-the-right-password"
    }
}

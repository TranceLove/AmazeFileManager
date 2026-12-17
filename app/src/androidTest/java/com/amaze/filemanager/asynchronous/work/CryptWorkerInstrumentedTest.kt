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

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import androidx.lifecycle.Observer
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class CryptWorkerInstrumentedTest {
    @get:Rule
    val notificationPermissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun encryptAndDecryptRunThroughWorkManagerAndRemoveKeystoreCredentials(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val credentials = KeystoreOperationCredentialStore(app)
            val workManager = WorkManager.getInstance(app)
            val directory = File(app.cacheDir, "crypto-worker-test-${System.nanoTime()}").apply { mkdirs() }
            val sourceContents = "work manager crypto round trip".toByteArray()
            val source = File(directory, "plain.txt").apply { writeBytes(sourceContents) }
            val encrypted = File(directory, "plain.txt.aes")
            val outputDirectory = File(directory, "decrypted").apply { mkdirs() }
            val operationIds = mutableListOf<String>()
            val scheduler =
                CryptoOperationScheduler(repository, credentials) { name, request ->
                    workManager.enqueueOperation(name, request)
                }

            try {
                val encryptPassword = PASSWORD.toCharArray()
                val encryptOperationId =
                    scheduler.enqueueEncrypt(
                        encryptRequest(source, encrypted),
                        encryptPassword,
                        source.name,
                    )
                operationIds.add(encryptOperationId)

                assertArrayEquals(CharArray(encryptPassword.size), encryptPassword)
                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinishedWork(workManager, repository, encryptOperationId))
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(encryptOperationId)?.state)
                assertTrue(encrypted.isFile)
                assertFalse(encrypted.readBytes().contentEquals(sourceContents))
                assertCredentialDeleted(credentials, encryptOperationId)

                val decryptPassword = PASSWORD.toCharArray()
                val decryptOperationId =
                    scheduler.enqueueDecrypt(
                        decryptRequest(encrypted, outputDirectory),
                        decryptPassword,
                        encrypted.name,
                    )
                operationIds.add(decryptOperationId)

                assertArrayEquals(CharArray(decryptPassword.size), decryptPassword)
                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinishedWork(workManager, repository, decryptOperationId))
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(decryptOperationId)?.state)
                assertArrayEquals(sourceContents, File(outputDirectory, source.name).readBytes())
                assertCredentialDeleted(credentials, decryptOperationId)
            } finally {
                operationIds.forEach { operationId ->
                    repository.getOperation(operationId)?.let { operation ->
                        app.getSystemService(NotificationManager::class.java).cancel(operation.notificationId)
                    }
                    credentials.delete(operationId)
                    withContext(Dispatchers.IO) {
                        app.operationDatabase.openHelper.writableDatabase.execSQL(
                            "DELETE FROM file_operations WHERE operation_id = ?",
                            arrayOf(operationId),
                        )
                    }
                }
                assertTrue(directory.deleteRecursively())
            }
        }

    @Test
    fun foregroundNotificationRemainsVisibleWhileCryptoRunsInBackground(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val credentials = KeystoreOperationCredentialStore(app)
            val workManager = WorkManager.getInstance(app)
            val notificationManager = app.getSystemService(NotificationManager::class.java)
            val directory = File(app.cacheDir, "crypto-background-test-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "large-plain.txt")
            val encrypted = File(directory, "large-plain.txt.aes")
            val operationIds = mutableListOf<String>()
            val scheduler =
                CryptoOperationScheduler(repository, credentials) { name, request ->
                    workManager.enqueueOperation(name, request)
                }

            try {
                writeLargeFixture(source)
                assertTrue(notificationManager.areNotificationsEnabled())
                assertTrue(
                    InstrumentationRegistry.getInstrumentation()
                        .uiAutomation
                        .performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME),
                )

                val password = PASSWORD.toCharArray()
                val operationId =
                    scheduler.enqueueEncrypt(
                        encryptRequest(source, encrypted),
                        password,
                        source.name,
                    )
                operationIds.add(operationId)
                assertArrayEquals(CharArray(password.size), password)
                val notificationId = requireNotNull(repository.getOperation(operationId)).notificationId
                var notificationVisible = false
                withTimeout(TIMEOUT_MILLIS) {
                    while (!notificationVisible && repository.getOperation(operationId)?.state?.isTerminal != true) {
                        notificationVisible =
                            notificationManager.activeNotifications.any { notification ->
                                notification.id == notificationId
                            }
                        if (!notificationVisible) delay(NOTIFICATION_POLL_MILLIS)
                    }
                }

                assertTrue("Foreground notification was not visible while the app was backgrounded.", notificationVisible)
                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinishedWork(workManager, repository, operationId))
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
                assertTrue(encrypted.isFile)
                assertCredentialDeleted(credentials, operationId)
            } finally {
                operationIds.forEach { operationId ->
                    repository.getOperation(operationId)?.let { operation ->
                        notificationManager.cancel(operation.notificationId)
                    }
                    credentials.delete(operationId)
                    withContext(Dispatchers.IO) {
                        app.operationDatabase.openHelper.writableDatabase.execSQL(
                            "DELETE FROM file_operations WHERE operation_id = ?",
                            arrayOf(operationId),
                        )
                    }
                }
                assertTrue(directory.deleteRecursively())
            }
        }

    private suspend fun awaitFinishedWork(
        workManager: WorkManager,
        repository: OperationRepository,
        operationId: String,
    ): WorkInfo.State {
        val workId = UUID.fromString(requireNotNull(repository.getOperation(operationId)?.workId))
        val work = workManager.getWorkInfoByIdLiveData(workId)
        val finished = CompletableDeferred<WorkInfo.State>()
        val observer =
            Observer<WorkInfo?> { info ->
                if (info?.state?.isFinished == true) {
                    finished.complete(info.state)
                }
            }
        withContext(Dispatchers.Main) { work.observeForever(observer) }
        return try {
            withTimeout(TIMEOUT_MILLIS) { finished.await() }
        } finally {
            withContext(Dispatchers.Main) { work.removeObserver(observer) }
        }
    }

    private suspend fun assertCredentialDeleted(
        credentials: KeystoreOperationCredentialStore,
        operationId: String,
    ) {
        val credential = credentials.read(operationId)
        try {
            assertNull(credential)
        } finally {
            credential?.fill('\u0000')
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
        credentialReference = "pending",
        source = source.toOperationSource(),
    )

    private fun decryptRequest(
        source: File,
        target: File,
    ) = DecryptRequest(
        sourcePath = source.absolutePath,
        targetPath = target.absolutePath,
        openMode = OpenMode.FILE,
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

    private fun writeLargeFixture(file: File) {
        val block = ByteArray(FIXTURE_BLOCK_SIZE) { FIXTURE_BYTE }
        FileOutputStream(file).use { output ->
            repeat(FIXTURE_BLOCK_COUNT) {
                output.write(block)
            }
        }
    }

    private companion object {
        const val PASSWORD = "crypto-worker-password"
        const val TIMEOUT_MILLIS = 60_000L
        const val NOTIFICATION_POLL_MILLIS = 10L
        const val FIXTURE_BLOCK_SIZE = 1024 * 1024
        const val FIXTURE_BLOCK_COUNT = 64
        const val FIXTURE_BYTE = 0x5a.toByte()
    }
}

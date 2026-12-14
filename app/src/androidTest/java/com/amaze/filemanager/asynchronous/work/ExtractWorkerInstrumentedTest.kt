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

import android.app.NotificationManager
import androidx.lifecycle.Observer
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class ExtractWorkerInstrumentedTest {
    @Test
    fun passwordRetriesUseSeparateWorkersAndRemoveKeystoreCredentials(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val credentials = KeystoreOperationCredentialStore(app)
            val workManager = WorkManager.getInstance(app)
            val directory = File(app.cacheDir, "extract-worker-test-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "content.txt").apply { writeText("archive content") }
            val archive = File(directory, "archive.zip")
            val password = "archive-password".toCharArray()
            val operationIds = mutableListOf<String>()
            try {
                ZipFile(archive, password).addFile(
                    source,
                    ZipParameters().apply {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                    },
                )
                val request = ExtractRequest(archive.absolutePath, emptyList(), File(directory, "out").absolutePath, true)
                val scheduler = ExtractOperationScheduler.create(app)

                suspend fun attempt(
                    secret: CharArray?,
                    retryOf: String? = null,
                ): String {
                    val id =
                        if (retryOf == null) {
                            scheduler.enqueue(request, secret, archive.name)
                        } else {
                            scheduler.retry(retryOf, requireNotNull(secret))
                        }
                    operationIds.add(id)
                    val workId = UUID.fromString(requireNotNull(repository.getOperation(id)?.workId))
                    val finished = CompletableDeferred<Unit>()
                    val work = workManager.getWorkInfoByIdLiveData(workId)
                    val observer =
                        Observer<WorkInfo?> { info ->
                            if (info?.state?.isFinished == true) finished.complete(Unit)
                        }
                    withContext(Dispatchers.Main) { work.observeForever(observer) }
                    try {
                        withTimeout(TIMEOUT_MILLIS) { finished.await() }
                    } finally {
                        withContext(Dispatchers.Main) { work.removeObserver(observer) }
                    }
                    assertNull(credentials.read(id))
                    return id
                }

                val first = attempt(null)
                assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(first)?.failureCode)
                val incorrect = "incorrect".toCharArray()
                val second = attempt(incorrect, first)
                assertEquals(ExtractWorker.FAILURE_CODE_PASSWORD, repository.getOperation(second)?.failureCode)
                assertArrayEquals(CharArray(incorrect.size), incorrect)
                val correct = password.copyOf()
                val third = attempt(correct, second)
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(third)?.state)
                assertEquals("archive content", File(request.outputDirectory, source.name).readText())
                assertArrayEquals(CharArray(correct.size), correct)
                assertEquals(3, operationIds.toSet().size)
            } finally {
                password.fill('\u0000')
                operationIds.forEach { id ->
                    repository.getOperation(id)?.let {
                        app.getSystemService(NotificationManager::class.java).cancel(it.notificationId)
                    }
                    credentials.delete(id)
                    withContext(Dispatchers.IO) {
                        app.operationDatabase.openHelper.writableDatabase.execSQL(
                            "DELETE FROM file_operations WHERE operation_id = ?",
                            arrayOf(id),
                        )
                    }
                }
                assertTrue(directory.deleteRecursively())
            }
        }

    private companion object {
        const val TIMEOUT_MILLIS = 30_000L
    }
}

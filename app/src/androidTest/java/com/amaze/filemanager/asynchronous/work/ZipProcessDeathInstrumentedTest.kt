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

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Random

class ZipProcessDeathInstrumentedTest {
    // The prepare stage waits for an external process kill; verify takes the partial archive hash.
    @Test
    fun zipWorkerDoesNotReplayAfterProcessDeath(): Unit =
        runBlocking {
            val arguments = InstrumentationRegistry.getArguments()
            val stage = arguments.getString("processDeathStage")
            assumeTrue(stage == "prepare" || stage == "verify" || stage == "cleanup")

            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val fixture = File(app.cacheDir, FIXTURE_DIRECTORY)
            val source = File(fixture, "source.bin")
            val archive = File(fixture, "output.zip")
            val preferences = app.getSharedPreferences(PREFERENCES, 0)

            if (stage == "prepare") {
                check(fixture.mkdir()) { "Process-death fixture already exists or could not be created." }
                val block = ByteArray(BLOCK_BYTES)
                Random(1).nextBytes(block)
                source.outputStream().buffered().use { output ->
                    repeat(BLOCK_COUNT) { output.write(block) }
                }
                check(preferences.edit().putString("sourceSha256", sha256(source)).commit())
                val workManager = WorkManager.getInstance(app)
                val scheduler =
                    ZipOperationScheduler(repository) { name, request ->
                        workManager.enqueueOperation(name, request)
                    }
                val operationId = scheduler.enqueueZip(ZipRequest(listOf(source.path), archive.path), "Process-death ZIP")
                check(preferences.edit().putString("operationId", operationId).commit())
                withTimeout(TIMEOUT_MILLIS) {
                    while (repository.getOperation(operationId)?.state != OperationState.RUNNING || archive.length() < BLOCK_BYTES) {
                        delay(POLL_MILLIS)
                    }
                }
                Log.i(TAG, READY)
                delay(TIMEOUT_MILLIS)
                error("The process was not killed while the ZIP operation was running.")
            } else if (stage == "verify") {
                val operationId = checkNotNull(preferences.getString("operationId", null))
                val expectedArchiveHash = checkNotNull(arguments.getString("archiveSha256"))
                val operation =
                    withTimeout(TIMEOUT_MILLIS) {
                        while (true) {
                            val current = repository.getOperation(operationId)
                            if (current?.state?.isTerminal == true) return@withTimeout current
                            delay(POLL_MILLIS)
                        }
                        error("Unreachable")
                    }
                assertEquals(OperationState.FAILED, operation.state)
                assertEquals("zip_interrupted", operation.failureCode)
                assertEquals(BLOCK_BYTES.toLong() * BLOCK_COUNT, source.length())
                assertEquals(preferences.getString("sourceSha256", null), sha256(source))
                assertTrue(archive.length() in 1 until source.length())
                assertEquals(expectedArchiveHash, sha256(archive))
                assertTrue(source.delete())
                assertTrue(archive.delete())
                assertTrue(fixture.delete())
                assertTrue(preferences.edit().clear().commit())
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            } else {
                val operationId = preferences.getString("operationId", null)
                if (operationId != null) {
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(operationId),
                    )
                }
                assertTrue(!source.exists() || source.delete())
                assertTrue(!archive.exists() || archive.delete())
                assertTrue(!fixture.exists() || fixture.delete())
                assertTrue(preferences.edit().clear().commit())
            }
        }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(BLOCK_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val FIXTURE_DIRECTORY = "workmanager-process-death-test"
        const val PREFERENCES = "workmanager-process-death-test"
        const val TAG = "ZipProcessDeathTest"
        const val READY = "ZIP_OPERATION_RUNNING"
        const val BLOCK_BYTES = 1024 * 1024
        const val BLOCK_COUNT = 192
        const val TIMEOUT_MILLIS = 120_000L
        const val POLL_MILLIS = 50L
    }
}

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
import com.amaze.filemanager.BuildConfig
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationState
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class ExtractWorkerArchiveCompatibilityTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @Test
    fun extractsSupportedArchiveFixturesThroughWorker(): Unit =
        runBlocking {
            val directory =
                File(workManagerTestRule.context.cacheDir, "extract-fixtures-${System.nanoTime()}")
                    .apply { mkdirs() }
            val fixtures =
                buildList {
                    addAll(
                        listOf(
                            "test-archive.zip",
                            "test-archive.tar",
                            "test-archive.tar.gz",
                            "test-archive.tar.lzma",
                            "test-archive.tar.xz",
                            "test-archive.tar.bz2",
                            "test-archive.7z",
                        ),
                    )
                    if (BuildConfig.FLAVOR == "play") {
                        addAll(
                            listOf(
                                "test-archive.rar",
                                "test-multipart-archive-v4.part1.rar",
                                "test-multipart-archive-v5.part1.rar",
                            ),
                        )
                    }
                }
            try {
                fixtures.forEach { fixture ->
                    val operation = extractFixture(directory, fixture)
                    assertEquals(fixture, OperationState.SUCCEEDED, operation.state)
                    assertTrue(
                        fixture,
                        File(directory, "$fixture-output").listFiles()?.isNotEmpty() == true,
                    )
                }
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun workerRejectsUnsafeArchiveFixtures(): Unit =
        runBlocking {
            val directory =
                File(workManagerTestRule.context.cacheDir, "extract-unsafe-${System.nanoTime()}")
                    .apply { mkdirs() }
            try {
                listOf(
                    "zip-slip.zip",
                    "zip-slip-win.zip",
                    "malicious.7z",
                    "malicious.tar.gz",
                    "malicious.tar.bz2",
                    "malicious.tar.xz",
                    "malicious.tar.lzma",
                ).forEach { fixture ->
                    val operation = extractFixture(directory, fixture)
                    assertEquals(fixture, OperationState.FAILED, operation.state)
                    assertFalse(fixture, operation.failureCode.isNullOrBlank())
                }
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun emptyArchivesRetainActionableFailureMessages(): Unit =
        runBlocking {
            val directory =
                File(workManagerTestRule.context.cacheDir, "extract-errors-${System.nanoTime()}")
                    .apply { mkdirs() }
            try {
                listOf("empty.zip", "empty.tar").forEach { fixture ->
                    val operation = extractFixture(directory, fixture)
                    assertEquals(fixture, OperationState.FAILED, operation.state)
                    assertEquals(
                        fixture,
                        workManagerTestRule.context.getString(
                            R.string.error_empty_archive,
                            File(directory, fixture).absolutePath,
                        ),
                        operation.failureSummary,
                    )
                }
            } finally {
                directory.deleteRecursively()
            }
        }

    private suspend fun extractFixture(
        directory: File,
        fixture: String,
    ): OperationEntity {
        val context = workManagerTestRule.context
        if (fixture.startsWith("test-multipart-archive-") && fixture.endsWith(".part1.rar")) {
            listOf(".part2.rar", ".part3.rar").forEach { suffix ->
                val part = fixture.removeSuffix(".part1.rar") + suffix
                val partFile = File(directory, part)
                requireNotNull(javaClass.getResourceAsStream("/$part")).use { input ->
                    partFile.outputStream().use(input::copyTo)
                }
            }
        }
        val archive = File(directory, fixture)
        requireNotNull(javaClass.getResourceAsStream("/$fixture")).use { input ->
            archive.outputStream().use(input::copyTo)
        }
        val output = File(directory, "$fixture-output")
        val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
        lateinit var work: OneTimeWorkRequest
        val scheduler =
            ExtractOperationScheduler(repository, MemoryCredentialStore()) { name, scheduled ->
                work = scheduled
                workManagerTestRule.workManager
                    .enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, scheduled)
                    .result.get()
            }
        val operationId =
            scheduler.enqueue(
                ExtractRequest(archive.absolutePath, emptyList(), output.absolutePath, true),
                null,
                fixture,
            )
        val manager = workManagerTestRule.workManager
        await().atMost(30, TimeUnit.SECONDS).until {
            manager.getWorkInfoById(work.id).get()?.state?.isFinished == true
        }
        return requireNotNull(repository.getOperation(operationId))
    }

    private class MemoryCredentialStore : com.amaze.filemanager.utils.security.OperationCredentialStore {
        override suspend fun store(
            operationId: String,
            credential: CharArray,
        ) = Unit

        override suspend fun read(operationId: String): CharArray? = null

        override suspend fun delete(operationId: String) = Unit
    }
}

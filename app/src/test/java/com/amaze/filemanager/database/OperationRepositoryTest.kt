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

package com.amaze.filemanager.database

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class OperationRepositoryTest {
    private lateinit var database: OperationDatabase
    private lateinit var repository: OperationRepository

    @Before
    fun setUp() {
        database =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext<Context>(),
                    OperationDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        repository = OperationRepository(database, now = { 1_000L })
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun createAndLoadRoundTripsAllRequestTypes() =
        runBlocking {
            val requests =
                listOf(
                    CopyRequest(
                        sourcePaths = listOf("/source/a"),
                        targetPath = "/target",
                        move = true,
                        openMode = OpenMode.UNKNOWN,
                        rootExplorer = true,
                        conflictSetting = ConflictSetting.RENAME,
                        sources =
                            listOf(
                                OperationSource(
                                    path = "/source/a",
                                    openMode = OpenMode.FILE,
                                    name = "a",
                                    size = 42L,
                                    lastModified = 1_000L,
                                    isDirectory = false,
                                ),
                            ),
                    ),
                    EncryptRequest(
                        sourcePath = "/source/plain",
                        targetPath = "/target/encrypted",
                        openMode = OpenMode.UNKNOWN,
                        aesCryptMode = true,
                        credentialReference = "credential-reference",
                        source =
                            OperationSource(
                                path = "/source/plain",
                                openMode = OpenMode.FILE,
                                name = "plain",
                                size = 15L,
                                lastModified = 1_000L,
                                isDirectory = false,
                            ),
                    ),
                    DecryptRequest(
                        sourcePath = "/source/encrypted",
                        targetPath = "/target/plain",
                        openMode = OpenMode.UNKNOWN,
                        credentialReference = "credential-reference",
                        source =
                            OperationSource(
                                path = "/source/encrypted",
                                openMode = OpenMode.FILE,
                                name = "encrypted",
                                size = 64L,
                                lastModified = 1_000L,
                                isDirectory = false,
                            ),
                    ),
                    ExtractRequest(
                        archivePath = "/source/archive.zip",
                        selectedEntries = listOf("one.txt"),
                        outputDirectory = "/target",
                        overwriteExisting = true,
                    ),
                    ZipRequest(
                        sourcePaths = listOf("/source/one.txt", "/source/two.txt"),
                        outputArchivePath = "/target/archive.zip",
                        compressionLevel = 6,
                    ),
                )

            requests.forEachIndexed { index, request ->
                val operationId = repository.createOperation(request, "operation-$index")

                assertEquals(request, repository.loadRequest(operationId))
                assertEquals(
                    OperationState.QUEUED,
                    database.operationDao().getOperation(operationId)?.state,
                )
                assertEquals(1_000 + index, database.operationDao().getOperation(operationId)?.notificationId)
            }
        }

    @Test
    fun queuedOperationCanOnlyBeClaimedOnceAndTerminalWorkCannotBeClaimed() =
        runBlocking {
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/target/archive.zip"),
                    "archive.zip",
                )
            val workId = java.util.UUID.randomUUID().toString()
            assertFalse(repository.claimQueuedOperation(operationId, workId))
            assertTrue(repository.attachWorkId(operationId, workId))
            assertFalse(repository.claimQueuedOperation(operationId, java.util.UUID.randomUUID().toString()))

            val claimResults =
                coroutineScope {
                    (1..12)
                        .map { async { repository.claimQueuedOperation(operationId, workId) } }
                        .awaitAll()
                }

            assertEquals(1, claimResults.count { it })
            assertTrue(repository.finishOperation(operationId, OperationState.SUCCEEDED))
            assertFalse(repository.claimQueuedOperation(operationId, workId))
        }

    @Test
    fun queuedCancellationIsTerminalAndCannotBeClaimed() =
        runBlocking {
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/target/archive.zip"),
                    "archive.zip",
                )

            val workId = java.util.UUID.randomUUID().toString()
            assertTrue(repository.attachWorkId(operationId, workId))
            assertTrue(repository.requestCancellation(operationId))
            val operation = database.operationDao().getOperation(operationId)
            assertEquals(OperationState.CANCELLED, operation?.state)
            assertEquals(true, operation?.cancellationRequested)
            assertEquals(1_000L, operation?.finishedAt)
            assertFalse(repository.claimQueuedOperation(operationId, workId))
        }

    @Test
    fun cachedExtractionCleanupIsPersistedAndWaitsForTerminalState() =
        runBlocking {
            val originalRequest =
                ExtractRequest("/cache/archive.zip", listOf("entry.txt"), "/cache/output", true)
            val operationId =
                repository.createOperation(
                    originalRequest,
                    "archive.zip",
                )

            assertFalse(repository.requestExtractCacheCleanup(operationId))
            assertTrue((repository.loadRequest(operationId) as ExtractRequest).deleteArchiveAfterCompletion)
            assertTrue((repository.loadRequest(operationId) as ExtractRequest).deleteOutputAfterCompletion)

            assertTrue(repository.finishOperation(operationId, OperationState.FAILED, ExtractPasswordFailure.REQUIRED))
            val retryId =
                repository.createOperation(
                    repository.loadRequest(operationId) as ExtractRequest,
                    "archive.zip",
                    retryOfOperationId = operationId,
                )
            assertFalse(repository.requestExtractCacheCleanup(operationId))
            assertTrue((repository.loadRequest(retryId) as ExtractRequest).deleteArchiveAfterCompletion)

            val workId = java.util.UUID.randomUUID().toString()
            assertTrue(repository.attachWorkId(retryId, workId))
            assertTrue(repository.claimQueuedOperation(retryId, workId))
            assertTrue(repository.finishOperation(retryId, OperationState.SUCCEEDED))
            assertTrue(repository.requestExtractCacheCleanup(operationId))
        }

    @Test
    fun progressHistoryIsBoundedAndTerminalPruningCascades() =
        runBlocking {
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/target/archive.zip"),
                    "archive.zip",
                )
            val workId = java.util.UUID.randomUUID().toString()
            assertTrue(repository.attachWorkId(operationId, workId))
            assertTrue(repository.claimQueuedOperation(operationId, workId))
            repeat(350) { index ->
                assertTrue(
                    repository.recordProgress(
                        OperationProgressSampleEntity(
                            operationId = operationId,
                            sampledAt = index.toLong(),
                            itemsTotal = 1,
                            itemsCompleted = 0,
                            bytesTotal = 350,
                            bytesCompleted = index.toLong(),
                            currentItem = "source",
                        ),
                    ),
                )
            }

            val samples = database.operationDao().getProgressSamples(operationId)
            assertEquals(OperationRepository.MAX_PROGRESS_SAMPLES, samples.size)
            assertEquals(50L, samples.first().sampledAt)
            assertEquals(349L, samples.last().bytesCompleted)

            assertTrue(repository.finishOperation(operationId, OperationState.SUCCEEDED))
            assertEquals(1, repository.pruneTerminalOperations(retentionCutoff = 1_001L))
            assertEquals(null, database.operationDao().getOperation(operationId))
            assertTrue(database.operationDao().getProgressSamples(operationId).isEmpty())
        }

    @Test
    fun invalidRequestsAreRejectedBeforeRecordsAreCreated() =
        runBlocking {
            val error =
                runCatching {
                    repository.createOperation(
                        ZipRequest(emptyList(), "/target/archive.zip"),
                        "archive.zip",
                    )
                }.exceptionOrNull()

            assertTrue(error is IllegalArgumentException)
            assertTrue(repository.observeProcessOperations(0L).blockingFirst().isEmpty())
        }
}

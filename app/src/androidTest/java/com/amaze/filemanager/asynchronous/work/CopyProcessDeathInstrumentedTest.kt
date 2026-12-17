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
import android.util.Log
import androidx.lifecycle.Observer
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Random

class CopyProcessDeathInstrumentedTest {
    @Test
    fun rootCopyOrMoveWorkerDoesNotReplayAfterProcessDeath(): Unit =
        runBlocking {
            val stage = InstrumentationRegistry.getArguments().getString("processDeathStage")
            val operationName = InstrumentationRegistry.getArguments().getString("processDeathOperation") ?: "copy"
            assumeTrue(operationName == "copy" || operationName == "move")
            val move = operationName == "move"
            assumeTrue(stage == "prepare" || stage == "verify" || stage == "cleanup")
            assumeTrue("Root access is required for this emulator test.", Shell.su("true").exec().code == 0)

            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val workManager = WorkManager.getInstance(app)
            val rootDirectory = if (move) ROOT_MOVE_DIRECTORY else ROOT_COPY_DIRECTORY
            val targetDirectory = "$rootDirectory/destination"
            val fixture = File(app.cacheDir, "$FIXTURE_DIRECTORY-$operationName")
            val source = File(fixture, SOURCE_NAME)
            val preferences = app.getSharedPreferences("$PREFERENCES-$operationName", 0)

            when (stage) {
                "prepare" ->
                    prepare(
                        repository,
                        workManager,
                        preferences,
                        fixture,
                        source,
                        rootDirectory,
                        targetDirectory,
                        operationName,
                        move,
                    )
                "verify" ->
                    verify(
                        app,
                        repository,
                        workManager,
                        preferences,
                        fixture,
                        source,
                        rootDirectory,
                        targetDirectory,
                        move,
                    )
                else -> cleanup(app, repository, preferences, fixture, source, rootDirectory)
            }
        }

    private suspend fun prepare(
        repository: OperationRepository,
        workManager: WorkManager,
        preferences: android.content.SharedPreferences,
        fixture: File,
        source: File,
        rootDirectory: String,
        targetDirectory: String,
        operationName: String,
        move: Boolean,
    ) {
        check(fixture.mkdir()) { "Process-death fixture already exists or could not be created." }
        check(Shell.su("test ! -e '$rootDirectory'").exec().code == 0) {
            "Root process-death fixture already exists."
        }
        val rootSetup = Shell.su("mkdir -p '$targetDirectory'").exec()
        check(rootSetup.code == 0) { "Unable to prepare the root process-death fixture." }

        val blockCount = if (move) MOVE_BLOCK_COUNT else COPY_BLOCK_COUNT
        val block = ByteArray(BLOCK_BYTES)
        Random(1).nextBytes(block)
        source.outputStream().buffered().use { output ->
            repeat(blockCount) { output.write(block) }
        }
        check(
            preferences.edit()
                .putString("sourceSha256", sha256(source))
                .putLong("sourceBytes", source.length())
                .commit(),
        )

        val scheduler =
            CopyOperationScheduler(repository) { name, request ->
                workManager.enqueueOperation(name, request)
            }
        val operationId =
            scheduler.enqueueCopy(
                rootRequest(source, targetDirectory, move),
                "Process-death root $operationName",
            )
        check(preferences.edit().putString("operationId", operationId).commit())

        withTimeout(TIMEOUT_MILLIS) {
            while (repository.getOperation(operationId)?.state != OperationState.RUNNING) {
                delay(POLL_MILLIS)
            }
        }
        Log.i(TAG, if (move) MOVE_READY else COPY_READY)
        delay(TIMEOUT_MILLIS)
        error("The process was not killed while the root operation was running.")
    }

    private suspend fun verify(
        app: AppConfig,
        repository: OperationRepository,
        workManager: WorkManager,
        preferences: android.content.SharedPreferences,
        fixture: File,
        source: File,
        rootDirectory: String,
        targetDirectory: String,
        move: Boolean,
    ) {
        val operationId = checkNotNull(preferences.getString("operationId", null))
        val expectedSourceHash = checkNotNull(preferences.getString("sourceSha256", null))
        val expectedSourceBytes = preferences.getLong("sourceBytes", -1)
        check(expectedSourceBytes > 0) { "Process-death source size is missing." }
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
        assertEquals("copy_interrupted", operation.failureCode)
        assertEquals(WorkInfo.State.FAILED, awaitFinishedWork(workManager, operation.workId))
        val targetFile = "$targetDirectory/$SOURCE_NAME"
        val targetState =
            if (move) {
                awaitStableRootMove(source, targetFile, expectedSourceBytes)
            } else {
                assertEquals(expectedSourceBytes, source.length())
                assertEquals(expectedSourceHash, sha256(source))
                rootTargetState(targetFile)
            }
        assertTrue(targetState.size in 1..expectedSourceBytes)
        delay(STABILITY_DELAY_MILLIS)
        assertEquals(targetState, rootTargetState(targetFile))
        if (move) {
            if (source.exists()) {
                assertEquals(expectedSourceBytes, source.length())
                assertEquals(expectedSourceHash, sha256(source))
            } else {
                assertEquals(expectedSourceBytes, targetState.size)
                assertEquals(expectedSourceHash, targetState.hash)
            }
        }

        cleanup(app, repository, preferences, fixture, source, rootDirectory, operationId)
    }

    private suspend fun cleanup(
        app: AppConfig,
        repository: OperationRepository,
        preferences: android.content.SharedPreferences,
        fixture: File,
        source: File,
        rootDirectory: String,
        operationId: String? = preferences.getString("operationId", null),
    ) {
        operationId?.let { id ->
            repository.getOperation(id)?.let { operation ->
                app.getSystemService(NotificationManager::class.java).cancel(operation.notificationId)
            }
            withContext(Dispatchers.IO) {
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(id),
                )
            }
        }
        assertTrue(!source.exists() || source.delete())
        assertTrue(!fixture.exists() || fixture.delete())
        val rootCleanup = Shell.su("rm -rf '$rootDirectory'").exec()
        assertEquals(rootCleanup.err.toString(), 0, rootCleanup.code)
        assertTrue(preferences.edit().clear().commit())
    }

    private suspend fun awaitFinishedWork(
        workManager: WorkManager,
        workIdValue: String?,
    ): WorkInfo.State {
        val workId = java.util.UUID.fromString(requireNotNull(workIdValue))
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

    private fun rootRequest(
        source: File,
        targetDirectory: String,
        move: Boolean,
    ) = CopyRequest(
        sourcePaths = listOf(source.absolutePath),
        targetPath = targetDirectory,
        move = move,
        openMode = OpenMode.ROOT,
        rootExplorer = true,
        conflictSetting = ConflictSetting.OVERWRITE,
        sources =
            listOf(
                OperationSource(
                    path = source.absolutePath,
                    openMode = OpenMode.ROOT,
                    name = source.name,
                    size = source.length(),
                    lastModified = source.lastModified(),
                    isDirectory = false,
                ),
            ),
    )

    private suspend fun awaitStableRootMove(
        source: File,
        targetFile: String,
        expectedSourceBytes: Long,
    ): RootTargetState {
        var previousSize = -1L
        var stableSince = System.currentTimeMillis()
        val deadline = stableSince + MOVE_TIMEOUT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            val size = rootTargetSize(targetFile)
            if (size != previousSize) {
                previousSize = size
                stableSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - stableSince >= MOVE_STABILITY_DELAY_MILLIS) {
                val targetState = rootTargetState(targetFile)
                if (source.exists() || targetState.size == expectedSourceBytes) return targetState
            }
            delay(POLL_MILLIS)
        }
        error("Root move did not reach a stable state.")
    }

    private fun rootTargetSize(targetFile: String): Long {
        val result =
            Shell.su(
                "if [ -f '$targetFile' ]; then stat -c %s '$targetFile'; else echo 0; fi",
            ).exec()
        assertEquals(result.err.toString(), 0, result.code)
        return checkNotNull(result.out.firstOrNull()?.toLongOrNull())
    }

    private fun rootTargetState(targetFile: String): RootTargetState {
        val result =
            Shell.su(
                "if [ -f '$targetFile' ]; then " +
                    "stat -c %s '$targetFile'; sha256sum '$targetFile'; " +
                    "else echo missing; fi",
            ).exec()
        assertEquals(result.err.toString(), 0, result.code)
        if (result.out.firstOrNull() == "missing") return RootTargetState(0, "missing")
        val size = checkNotNull(result.out.firstOrNull()?.toLongOrNull())
        val hash = checkNotNull(result.out.getOrNull(1)?.substringBefore(' '))
        return RootTargetState(size, hash)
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

    private data class RootTargetState(
        val size: Long,
        val hash: String,
    )

    private companion object {
        const val FIXTURE_DIRECTORY = "workmanager-process-death-test"
        const val PREFERENCES = "workmanager-copy-process-death-test"
        const val ROOT_COPY_DIRECTORY = "/data/local/tmp/amaze-copy-process-death-test"
        const val ROOT_MOVE_DIRECTORY = "/sdcard/Documents/AmazeWorkManagerTest/amaze-move-process-death-test"
        const val SOURCE_NAME = "source.bin"
        const val TAG = "CopyDeathTest"
        const val COPY_READY = "COPY_OPERATION_RUNNING"
        const val MOVE_READY = "MOVE_OPERATION_RUNNING"
        const val BLOCK_BYTES = 1024 * 1024
        const val COPY_BLOCK_COUNT = 256
        const val MOVE_BLOCK_COUNT = 256
        const val TIMEOUT_MILLIS = 120_000L
        const val MOVE_TIMEOUT_MILLIS = 120_000L
        const val STABILITY_DELAY_MILLIS = 500L
        const val MOVE_STABILITY_DELAY_MILLIS = 3_000L
        const val POLL_MILLIS = 50L
    }
}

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
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class ZipOperationRunnerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun createsArchiveAndReportsCompletedItemsAndBytes(): Unit =
        runBlocking {
            val directory = File(context.cacheDir, "zip-runner-success").apply { mkdirs() }
            val sourceDirectory = File(directory, "source").apply { mkdirs() }
            val sourceFile = File(sourceDirectory, "entry.txt").apply { writeText("archive content") }
            val output = File(directory, "output.zip")
            val reporter = RecordingProgressReporter()
            val runner =
                ZipOperationRunner(
                    openOutputStream = { FileOutputStream(it) },
                    progressReporter = reporter,
                    cancellationChecker = RecordingCancellationChecker(),
                    bytesTotal = sourceFile.length(),
                )

            runner.run(
                ZipRequest(listOf(sourceDirectory.absolutePath), output.absolutePath, compressionLevel = 0),
                output,
            )

            ZipFile(output).use { archive ->
                assertEquals(
                    "archive content",
                    archive.getInputStream(archive.getEntry("source/entry.txt")).bufferedReader().use { it.readText() },
                )
            }
            assertEquals(1L, reporter.progress.last().itemsCompleted)
            assertEquals(sourceFile.length(), reporter.progress.last().bytesCompleted)
            assertEquals(sourceFile.length(), reporter.progress.last().bytesTotal)
            directory.deleteRecursively()
        }

    @Test
    fun cancellationDuringStreamCopyDeletesPartialArchive(): Unit =
        runBlocking {
            val directory = File(context.cacheDir, "zip-runner-cancel").apply { mkdirs() }
            val sourceFile = File(directory, "large.bin").apply { writeBytes(ByteArray(64 * 1024)) }
            val output = File(directory, "partial.zip")
            val cancellationChecker = RecordingCancellationChecker()
            val reporter =
                RecordingProgressReporter {
                    cancellationChecker.cancelled = true
                }
            val runner =
                ZipOperationRunner(
                    openOutputStream = { FileOutputStream(it) },
                    progressReporter = reporter,
                    cancellationChecker = cancellationChecker,
                    bytesTotal = sourceFile.length(),
                )

            try {
                runner.run(ZipRequest(listOf(sourceFile.absolutePath), output.absolutePath), output)
                fail("Expected ZIP operation cancellation.")
            } catch (_: CancellationException) {
                assertFalse(output.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun cancellationBeforeOutputOpensPreservesExistingArchive() =
        runBlocking {
            val directory = File(context.cacheDir, "zip-runner-queued-cancel").apply { mkdirs() }
            val sourceFile = File(directory, "source.txt").apply { writeText("new data") }
            val output = File(directory, "existing.zip").apply { writeText("existing archive") }
            val cancellationChecker = RecordingCancellationChecker().apply { cancelled = true }
            val runner =
                ZipOperationRunner(
                    openOutputStream = { FileOutputStream(it) },
                    progressReporter = RecordingProgressReporter(),
                    cancellationChecker = cancellationChecker,
                    bytesTotal = sourceFile.length(),
                )

            try {
                runner.run(ZipRequest(listOf(sourceFile.absolutePath), output.absolutePath), output)
                fail("Expected ZIP operation cancellation.")
            } catch (_: CancellationException) {
                assertEquals("existing archive", output.readText())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun sourceReadFailureDeletesPartialArchive() =
        runBlocking {
            val directory = File(context.cacheDir, "zip-runner-failure").apply { mkdirs() }
            val missingSource = File(directory, "missing.bin")
            val output = File(directory, "partial.zip")
            val runner =
                ZipOperationRunner(
                    openOutputStream = { FileOutputStream(it) },
                    progressReporter = RecordingProgressReporter(),
                    cancellationChecker = RecordingCancellationChecker(),
                    bytesTotal = 1L,
                )

            try {
                runner.run(ZipRequest(listOf(missingSource.absolutePath), output.absolutePath), output)
                fail("Expected a source read failure.")
            } catch (_: IOException) {
                assertFalse(output.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun progressFailureDeletesPartialArchive() =
        runBlocking {
            val directory = File(context.cacheDir, "zip-runner-progress-failure").apply { mkdirs() }
            val sourceFile = File(directory, "source.bin").apply { writeBytes(ByteArray(16 * 1024)) }
            val output = File(directory, "partial.zip")
            val runner =
                ZipOperationRunner(
                    openOutputStream = { FileOutputStream(it) },
                    progressReporter =
                        RecordingProgressReporter {
                            throw IllegalStateException("Progress could not be persisted.")
                        },
                    cancellationChecker = RecordingCancellationChecker(),
                    bytesTotal = sourceFile.length(),
                )

            try {
                runner.run(ZipRequest(listOf(sourceFile.absolutePath), output.absolutePath), output)
                fail("Expected progress reporting failure.")
            } catch (_: IllegalStateException) {
                assertFalse(output.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    private class RecordingProgressReporter(
        private val onProgress: () -> Unit = {},
    ) : OperationProgressReporter {
        val progress = mutableListOf<OperationProgress>()

        override suspend fun report(
            progress: OperationProgress,
            finalUpdate: Boolean,
        ) {
            this.progress += progress
            onProgress()
        }

        override suspend fun markStalled() = Unit

        override suspend fun markResumed() = Unit

        override fun stopMonitoring() = Unit
    }

    private class RecordingCancellationChecker : OperationCancellationChecker {
        var cancelled = false

        override suspend fun isCancellationRequested(): Boolean = cancelled

        override suspend fun throwIfCancellationRequested() {
            if (cancelled) throw CancellationException("Test operation cancelled.")
        }
    }
}

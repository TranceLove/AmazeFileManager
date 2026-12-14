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
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.fileoperations.filesystem.compressed.ArchivePasswordCache
import com.amaze.filemanager.filesystem.FileUtil
import com.amaze.filemanager.filesystem.compressed.extractcontents.Extractor
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class ExtractOperationRunnerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun extractsOnlySelectedEntriesAndReportsFinalProgress() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val archive = File(directory, "source.zip")
                createArchive(archive)
                val output = File(directory, "output")
                val progress = CopyOnWriteArrayList<OperationProgress>()
                val runner =
                    ExtractOperationRunner(
                        context = context,
                        progressReporter = RecordingProgressReporter(progress),
                        cancellationChecker = cancellationChecker { false },
                    )

                val result =
                    runner.run(
                        ExtractRequest(
                            archivePath = archive.absolutePath,
                            selectedEntries = listOf("chosen.txt"),
                            outputDirectory = output.absolutePath,
                            overwriteExisting = true,
                        ),
                    )

                assertEquals(emptyList<String>(), result?.invalidArchiveEntries)
                assertEquals("chosen", File(output, "chosen.txt").readText())
                assertFalse(File(output, "skipped.txt").exists())
                assertTrue(progress.any { it.bytesCompleted == 6L })
                assertEquals(1L, progress.last().itemsCompleted)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun extractionOverwritesExistingOutputWhenRequested() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val archive = File(directory, "source.zip").also(::createArchive)
                val output = File(directory, "output").apply { mkdirs() }
                val existing = File(output, "chosen.txt").apply { writeText("old content") }
                val runner =
                    ExtractOperationRunner(
                        context,
                        RecordingProgressReporter(CopyOnWriteArrayList()),
                        cancellationChecker { false },
                    )

                runner.run(ExtractRequest(archive.absolutePath, listOf("chosen.txt"), output.absolutePath, true))

                assertEquals("chosen", existing.readText())
                assertFalse(File(output, "skipped.txt").exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun passwordAttemptsAreIndependentOfSharedArchiveCache() =
        runBlocking {
            val directory = createTempDirectory()
            val archive = File(directory, "encrypted.zip")
            val source = File(directory, "secret.txt").apply { writeText("encrypted content") }
            val password = "correct-password".toCharArray()
            try {
                ZipFile(archive, password).addFile(
                    source,
                    ZipParameters().apply {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                    },
                )
                val request =
                    ExtractRequest(
                        archivePath = archive.absolutePath,
                        selectedEntries = emptyList(),
                        outputDirectory = File(directory, "output").absolutePath,
                        overwriteExisting = true,
                    )
                val runner =
                    ExtractOperationRunner(
                        context,
                        RecordingProgressReporter(CopyOnWriteArrayList()),
                        cancellationChecker { false },
                    )
                ArchivePasswordCache.getInstance()[archive.absolutePath] = "correct-password"

                val missing = runCatching { runner.run(request) }.exceptionOrNull()
                val wrong = runCatching { runner.run(request, "incorrect".toCharArray()) }.exceptionOrNull()
                ArchivePasswordCache.getInstance()[archive.absolutePath] = "incorrect"
                val result = runner.run(request, password)

                assertTrue(missing is PasswordRequiredException)
                assertTrue(wrong is PasswordRequiredException)
                assertEquals(emptyList<String>(), result?.invalidArchiveEntries)
                assertEquals("encrypted content", File(request.outputDirectory, source.name).readText())
            } finally {
                ArchivePasswordCache.getInstance().remove(archive.absolutePath)
                password.fill('\u0000')
                directory.deleteRecursively()
            }
        }

    @Test
    fun cancellationDuringEntryStopsExtraction() =
        runBlocking {
            val directory = createTempDirectory()
            val cancellationRequested = AtomicBoolean(false)
            val chunksWritten = AtomicInteger()
            val progress =
                object : OperationProgressReporter {
                    override suspend fun report(
                        progress: OperationProgress,
                        finalUpdate: Boolean,
                    ) {
                        if (progress.bytesCompleted > 0) {
                            cancellationRequested.set(true)
                        }
                    }

                    override suspend fun markStalled() = Unit

                    override suspend fun markResumed() = Unit

                    override fun stopMonitoring() = Unit
                }
            val runner =
                ExtractOperationRunner(
                    context = context,
                    progressReporter = progress,
                    cancellationChecker = cancellationChecker { cancellationRequested.get() },
                    extractorFactory = { _, _, _, listener, updatePosition ->
                        object : Extractor(
                            context,
                            "archive.zip",
                            directory.absolutePath,
                            listener,
                            updatePosition,
                        ) {
                            override fun extractWithFilter(filter: Filter) {
                                listener.onStart(100, "entry.txt")
                                repeat(100) {
                                    if (listener.isCancelled) return@repeat
                                    chunksWritten.incrementAndGet()
                                    updatePosition.updatePosition(1)
                                    Thread.sleep(2)
                                }
                                listener.onFinish()
                            }
                        }
                    },
                    cancellationPollMillis = 1,
                )

            try {
                var wasCancelled = false
                try {
                    runner.run(
                        ExtractRequest(
                            archivePath = "archive.zip",
                            selectedEntries = emptyList(),
                            outputDirectory = directory.absolutePath,
                            overwriteExisting = true,
                        ),
                    )
                } catch (exception: CancellationException) {
                    wasCancelled = true
                }

                assertTrue(wasCancelled)
                assertTrue(cancellationRequested.get())
                assertTrue(chunksWritten.get() < 100)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun unavailableOutputStreamFailsExtractionForSupportedArchiveTypes() =
        runBlocking {
            val directory = createTempDirectory()
            val output = File(directory, "output").apply { mkdirs() }
            val zip = File(directory, "source.zip").also(::createArchive)
            val tar = File(directory, "source.tar")
            val gzip = File(directory, "source.gz")
            val sevenZip = File(directory, "source.7z")
            try {
                TarArchiveOutputStream(FileOutputStream(tar)).use { archive ->
                    val content = "archive content".toByteArray()
                    val entry = TarArchiveEntry("content.txt").apply { size = content.size.toLong() }
                    archive.putArchiveEntry(entry)
                    archive.write(content)
                    archive.closeArchiveEntry()
                }
                GZIPOutputStream(FileOutputStream(gzip)).use { it.write("archive content".toByteArray()) }
                requireNotNull(javaClass.getResourceAsStream("/test-archive.7z")).use { input ->
                    sevenZip.outputStream().use { input.copyTo(it) }
                }
                val runner =
                    ExtractOperationRunner(
                        context,
                        RecordingProgressReporter(CopyOnWriteArrayList()),
                        cancellationChecker { false },
                    )
                mockkStatic(FileUtil::class)
                every { FileUtil.getOutputStream(any(), any()) } returns null
                for (archive in listOf(zip, tar, gzip, sevenZip)) {
                    val failure =
                        runCatching {
                            runner.run(ExtractRequest(archive.absolutePath, emptyList(), output.absolutePath, true))
                        }.exceptionOrNull()
                    assertTrue("${archive.extension} returned $failure", failure is Extractor.OutputFileException)
                }
            } finally {
                unmockkStatic(FileUtil::class)
                directory.deleteRecursively()
            }
        }

    private fun createArchive(archive: File) {
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry("chosen.txt"))
            zip.write("chosen".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("skipped.txt"))
            zip.write("skipped".toByteArray())
            zip.closeEntry()
        }
    }

    private fun createTempDirectory(): File =
        File(context.cacheDir, "extract-runner-${System.nanoTime()}").apply {
            check(mkdirs()) { "Unable to create extraction test directory." }
        }

    private fun cancellationChecker(isRequested: () -> Boolean): OperationCancellationChecker =
        object : OperationCancellationChecker {
            override suspend fun isCancellationRequested(): Boolean = isRequested()

            override suspend fun throwIfCancellationRequested() {
                if (isCancellationRequested()) {
                    throw CancellationException("Test cancellation requested.")
                }
            }
        }

    private class RecordingProgressReporter(
        private val progress: MutableList<OperationProgress>,
    ) : OperationProgressReporter {
        override suspend fun report(
            progress: OperationProgress,
            finalUpdate: Boolean,
        ) {
            this.progress += progress
        }

        override suspend fun markStalled() = Unit

        override suspend fun markResumed() = Unit

        override fun stopMonitoring() = Unit
    }
}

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

import android.os.Build
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.CancellationException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipOperationRunner(
    private val openOutputStream: (File) -> OutputStream?,
    private val progressReporter: OperationProgressReporter,
    private val cancellationChecker: OperationCancellationChecker,
    private val bytesTotal: Long,
    private val deletePartialOutput: (File) -> Boolean = File::delete,
) {
    suspend fun run(
        request: ZipRequest,
        outputFile: File,
    ) {
        request.validate()
        var bytesCompleted = 0L
        var itemsCompleted = 0L
        var outputStarted = false
        try {
            cancellationChecker.throwIfCancellationRequested()
            val output =
                openOutputStream(outputFile)
                    ?: throw IOException("Unable to open the archive output.")
            outputStarted = true
            ZipOutputStream(BufferedOutputStream(output)).use { zipOutputStream ->
                request.compressionLevel?.let(zipOutputStream::setLevel)
                request.sourcePaths.forEach { sourcePath ->
                    cancellationChecker.throwIfCancellationRequested()
                    val source = File(sourcePath)
                    compressFile(source, "", source.name, zipOutputStream) { bytesRead ->
                        bytesCompleted += bytesRead
                        progressReporter.report(
                            OperationProgress(
                                itemsTotal = request.sourcePaths.size.toLong(),
                                itemsCompleted = itemsCompleted,
                                bytesTotal = bytesTotal,
                                bytesCompleted = bytesCompleted,
                                currentItem = source.name,
                            ),
                        )
                    }
                    itemsCompleted++
                }
            }
            cancellationChecker.throwIfCancellationRequested()
            progressReporter.report(
                OperationProgress(
                    itemsTotal = request.sourcePaths.size.toLong(),
                    itemsCompleted = itemsCompleted,
                    bytesTotal = bytesTotal,
                    bytesCompleted = bytesCompleted,
                    currentItem = request.sourcePaths.lastOrNull()?.let(::File)?.name,
                ),
                finalUpdate = true,
            )
        } catch (exception: CancellationException) {
            if (outputStarted) deletePartialArchive(outputFile, exception)
            throw exception
        } catch (exception: IOException) {
            if (outputStarted) deletePartialArchive(outputFile, exception)
            throw exception
        } catch (exception: RuntimeException) {
            if (outputStarted) deletePartialArchive(outputFile, exception)
            throw exception
        }
    }

    private suspend fun compressFile(
        file: File,
        path: String,
        currentItem: String,
        zipOutputStream: ZipOutputStream,
        onBytesWritten: suspend (Long) -> Unit,
    ) {
        cancellationChecker.throwIfCancellationRequested()
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                compressFile(
                    child,
                    "${entryPrefix(path)}${file.name}",
                    currentItem,
                    zipOutputStream,
                    onBytesWritten,
                )
            }
            return
        }

        zipOutputStream.putNextEntry(createZipEntry(file, path))
        FileInputStream(file).buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                cancellationChecker.throwIfCancellationRequested()
                val bytesRead = input.read(buffer)
                if (bytesRead < 0) break
                zipOutputStream.write(buffer, 0, bytesRead)
                onBytesWritten(bytesRead.toLong())
            }
        }
        zipOutputStream.closeEntry()
    }

    private fun createZipEntry(
        file: File,
        path: String,
    ): ZipEntry =
        ZipEntry("${entryPrefix(path)}${file.name}").apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attributes =
                    Files.readAttributes(
                        Paths.get(file.absolutePath),
                        BasicFileAttributes::class.java,
                    )
                setCreationTime(attributes.creationTime())
                    .setLastAccessTime(attributes.lastAccessTime())
                    .lastModifiedTime = attributes.lastModifiedTime()
            } else {
                time = file.lastModified()
            }
        }

    private fun entryPrefix(path: String): String = if (path.isEmpty()) path else "$path/"

    private fun deletePartialArchive(
        outputFile: File,
        originalFailure: Throwable,
    ) {
        try {
            if (outputFile.exists() && !deletePartialOutput(outputFile) && outputFile.exists()) {
                originalFailure.addSuppressed(IOException("Unable to remove the partial archive."))
            }
        } catch (exception: IOException) {
            originalFailure.addSuppressed(exception)
        } catch (exception: RuntimeException) {
            originalFailure.addSuppressed(exception)
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 8 * 1024
    }
}

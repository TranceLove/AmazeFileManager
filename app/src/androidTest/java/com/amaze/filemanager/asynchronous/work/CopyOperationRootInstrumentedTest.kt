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

import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class CopyOperationRootInstrumentedTest {
    @Test
    fun rootCopyAndMoveRunThroughCopyWorkerRunner(): Unit =
        runBlocking {
            assumeTrue("Root access is required for this emulator test.", Shell.su("true").exec().code == 0)
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val fixtureId = UUID.randomUUID().toString()
            val rootDirectory = "/data/local/tmp/amaze-copy-root-$fixtureId"
            val copySource = File(context.cacheDir, "root-copy-$fixtureId.txt")
            val moveSource = File(context.cacheDir, "root-move-$fixtureId.txt")
            val copiedContents = "root copied contents"
            val movedContents = "root moved contents"
            val rootSetup = Shell.su("mkdir -p '$rootDirectory/copy' '$rootDirectory/move'").exec()
            assertEquals(rootSetup.err.toString(), 0, rootSetup.code)
            try {
                copySource.writeText(copiedContents)
                val copyResult =
                    CopyOperationRunner(
                        context = context,
                        progressReporter = NoOpProgressReporter,
                        cancellationChecker = NoOpCancellationChecker,
                    ).run(rootRequest(copySource, "$rootDirectory/copy", move = false))

                assertEquals(emptyList<String>(), copyResult.failedSourcePaths)
                assertEquals(copiedContents, rootFileContents("$rootDirectory/copy/${copySource.name}"))
                assertTrue(copySource.exists())

                moveSource.writeText(movedContents)
                val moveResult =
                    CopyOperationRunner(
                        context = context,
                        progressReporter = NoOpProgressReporter,
                        cancellationChecker = NoOpCancellationChecker,
                    ).run(rootRequest(moveSource, "$rootDirectory/move", move = true))

                assertEquals(emptyList<String>(), moveResult.failedSourcePaths)
                assertEquals(movedContents, rootFileContents("$rootDirectory/move/${moveSource.name}"))
                assertFalse(moveSource.exists())
            } finally {
                copySource.delete()
                moveSource.delete()
                val cleanup = Shell.su("rm -rf '$rootDirectory'").exec()
                assertEquals(cleanup.err.toString(), 0, cleanup.code)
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

    private fun rootFileContents(path: String): String {
        val result = Shell.su("cat '$path'").exec()
        assertEquals(result.err.toString(), 0, result.code)
        return result.out.joinToString("\n")
    }

    private object NoOpProgressReporter : OperationProgressReporter {
        override suspend fun report(
            progress: OperationProgress,
            finalUpdate: Boolean,
        ) = Unit

        override suspend fun markStalled() = Unit

        override suspend fun markResumed() = Unit

        override fun stopMonitoring() = Unit
    }

    private object NoOpCancellationChecker : OperationCancellationChecker {
        override suspend fun isCancellationRequested(): Boolean = false

        override suspend fun throwIfCancellationRequested() = Unit
    }
}

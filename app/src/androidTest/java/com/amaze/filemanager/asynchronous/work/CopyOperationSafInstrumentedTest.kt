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
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Observer
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.filesystem.SafRootHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class CopyOperationSafInstrumentedTest {
    @Test
    fun grantedDocumentTreeSupportsCopyAndMoveThroughWorkManager(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val workManager = WorkManager.getInstance(app)
            val notificationManager = app.getSystemService(NotificationManager::class.java)
            val previousSafRoot = SafRootHolder.uriRoot
            val treePermission =
                app.contentResolver.persistedUriPermissions.firstOrNull { permission ->
                    permission.isReadPermission &&
                        permission.isWritePermission &&
                        permission.uri.authority == EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY &&
                        permission.uri.path?.contains("/tree/") == true &&
                        DocumentsContract.getTreeDocumentId(permission.uri)
                            .endsWith(TEST_FOLDER_NAME)
                }
            assumeTrue(
                "Grant Amaze access to Documents/$TEST_FOLDER_NAME using the Android folder picker.",
                treePermission != null,
            )
            val treeUri = requireNotNull(treePermission).uri
            val treeRoot =
                requireNotNull(DocumentFile.fromTreeUri(app, treeUri)) {
                    "Unable to open the granted document tree."
                }
            val testDirectoryName = "copy-worker-${UUID.randomUUID()}"
            val targetPath = "${treeUri.toString().trimEnd('/')}/$testDirectoryName"
            val localDirectory = File(app.cacheDir, "copy-saf-test-${System.nanoTime()}")
            val copySource = File(localDirectory, "saf-copy.txt")
            val moveSource = File(localDirectory, "saf-move.txt")
            val operationIds = mutableListOf<String>()
            var targetDirectory: DocumentFile? = null
            val scheduler =
                CopyOperationScheduler(repository) { name, request ->
                    workManager.enqueueOperation(name, request)
                }

            try {
                SafRootHolder.uriRoot = treeUri
                targetDirectory =
                    requireNotNull(treeRoot.createDirectory(testDirectoryName)) {
                        "Unable to create the SAF test directory."
                    }
                check(localDirectory.mkdirs()) { "Unable to create local SAF test files." }
                copySource.writeText(COPY_CONTENTS)
                val copyOperationId =
                    scheduler.enqueueCopy(
                        request(copySource, targetPath, move = false),
                        copySource.name,
                    )
                operationIds.add(copyOperationId)

                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinishedWork(workManager, repository, copyOperationId))
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(copyOperationId)?.state)
                assertArrayEquals(
                    COPY_CONTENTS.toByteArray(),
                    readDocument(requireNotNull(targetDirectory), copySource.name),
                )
                assertTrue(copySource.exists())

                moveSource.writeText(MOVE_CONTENTS)
                val moveOperationId =
                    scheduler.enqueueCopy(
                        request(moveSource, targetPath, move = true),
                        moveSource.name,
                    )
                operationIds.add(moveOperationId)

                assertEquals(WorkInfo.State.SUCCEEDED, awaitFinishedWork(workManager, repository, moveOperationId))
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(moveOperationId)?.state)
                assertArrayEquals(MOVE_CONTENTS.toByteArray(), readDocument(requireNotNull(targetDirectory), moveSource.name))
                assertFalse(moveSource.exists())
            } finally {
                try {
                    operationIds.forEach { operationId ->
                        repository.getOperation(operationId)?.let { operation ->
                            notificationManager.cancel(operation.notificationId)
                        }
                        withContext(Dispatchers.IO) {
                            app.operationDatabase.openHelper.writableDatabase.execSQL(
                                "DELETE FROM file_operations WHERE operation_id = ?",
                                arrayOf(operationId),
                            )
                        }
                    }
                } finally {
                    try {
                        targetDirectory?.let { directory ->
                            directory.listFiles().forEach { child ->
                                check(child.delete()) { "Unable to remove a SAF test output." }
                            }
                            check(directory.delete()) { "Unable to remove the SAF test directory." }
                        }
                    } finally {
                        try {
                            if (localDirectory.exists()) {
                                check(localDirectory.deleteRecursively()) {
                                    "Unable to remove local SAF test files."
                                }
                            }
                        } finally {
                            SafRootHolder.uriRoot = previousSafRoot
                        }
                    }
                }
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

    private fun request(
        source: File,
        targetPath: String,
        move: Boolean,
    ) = CopyRequest(
        sourcePaths = listOf(source.absolutePath),
        targetPath = targetPath,
        move = move,
        openMode = OpenMode.DOCUMENT_FILE,
        rootExplorer = false,
        conflictSetting = ConflictSetting.OVERWRITE,
        sources = listOf(source.toOperationSource()),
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

    private fun readDocument(
        directory: DocumentFile,
        name: String,
    ): ByteArray {
        val document =
            requireNotNull(directory.findFile(name)) {
                "Expected copied document was not created."
            }
        return requireNotNull(
            ApplicationProvider.getApplicationContext<AppConfig>()
                .contentResolver
                .openInputStream(document.uri),
        ).use { it.readBytes() }
    }

    private companion object {
        const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
        const val TEST_FOLDER_NAME = "AmazeWorkManagerTest"
        const val COPY_CONTENTS = "copy through a granted SAF tree"
        const val MOVE_CONTENTS = "move through a granted SAF tree"
        const val TIMEOUT_MILLIS = 60_000L
    }
}

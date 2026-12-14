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
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.filesystem.files.CryptOperationCallbacks
import com.amaze.filemanager.filesystem.files.CryptUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.ArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class CryptOperationRunnerTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun encryptAndDecryptAesCryptFileAndClearCredentials() =
        runBlocking {
            val directory = File(context.cacheDir, "crypto-runner-test").apply { mkdirs() }
            val sourceFile = File(directory, "plain.txt").apply { writeText("test contents") }
            val encryptedFile = File(directory, "plain.txt.aes")
            val restoredDirectory = File(directory, "restored").apply { mkdirs() }
            val credential = "correct horse".toCharArray()
            val reporter = RecordingProgressReporter()
            val runner = CryptOperationRunner(context, reporter, NoCancellationChecker)

            val encryptResult =
                runner.encrypt(
                    EncryptRequest(
                        sourcePath = sourceFile.absolutePath,
                        targetPath = encryptedFile.absolutePath,
                        openMode = OpenMode.FILE,
                        aesCryptMode = true,
                        credentialReference = "credential-reference",
                        source = sourceFile.toOperationSource(),
                    ),
                    credential,
                )

            assertTrue(encryptResult.failedSourcePaths.isEmpty())
            assertArrayEquals(CharArray("correct horse".length), credential)
            assertTrue(encryptedFile.exists())

            val decryptCredential = "correct horse".toCharArray()
            val decryptResult =
                runner.decrypt(
                    DecryptRequest(
                        sourcePath = encryptedFile.absolutePath,
                        targetPath = restoredDirectory.absolutePath,
                        openMode = OpenMode.FILE,
                        credentialReference = "credential-reference",
                        source = encryptedFile.toOperationSource(),
                    ),
                    decryptCredential,
                )

            assertTrue(decryptResult.failedSourcePaths.isEmpty())
            assertArrayEquals(CharArray("correct horse".length), decryptCredential)
            assertEquals(
                sourceFile.readText(),
                File(restoredDirectory, sourceFile.name).readText(),
            )
            val finalProgress = requireNotNull(reporter.latestProgress)
            assertEquals(1L, finalProgress.itemsCompleted)
            assertTrue(finalProgress.bytesCompleted < requireNotNull(finalProgress.bytesTotal))
            directory.deleteRecursively()
            Unit
        }

    @Test
    fun cancellationBeforeWorkClearsCredentialAndDoesNotCreateOutput() =
        runBlocking {
            val directory = File(context.cacheDir, "crypto-cancel-test").apply { mkdirs() }
            val sourceFile = File(directory, "plain.txt").apply { writeText("test contents") }
            val encryptedFile = File(directory, "plain.txt.aes")
            val credential = "secret".toCharArray()
            val runner =
                CryptOperationRunner(
                    context,
                    RecordingProgressReporter(),
                    object : OperationCancellationChecker {
                        override suspend fun isCancellationRequested(): Boolean = true

                        override suspend fun throwIfCancellationRequested() {
                            throw CancellationException("Test cancellation.")
                        }
                    },
                )

            val error =
                runCatching {
                    runner.encrypt(
                        EncryptRequest(
                            sourcePath = sourceFile.absolutePath,
                            targetPath = encryptedFile.absolutePath,
                            openMode = OpenMode.FILE,
                            aesCryptMode = true,
                            credentialReference = "credential-reference",
                            source = sourceFile.toOperationSource(),
                        ),
                        credential,
                    )
                }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertArrayEquals(CharArray("secret".length), credential)
            assertTrue(!encryptedFile.exists())
            directory.deleteRecursively()
            Unit
        }

    @Test
    fun cancellationDuringEncryptionRemovesPartialOutput() {
        val directory = File(context.cacheDir, "crypto-midstream-cancel-test").apply { mkdirs() }
        val sourceFile =
            File(directory, "plain.txt")
                .apply { writeBytes(ByteArray(1024 * 1024) { it.toByte() }) }
        val encryptedFile = File(directory, "plain.txt.aes")
        val credential = "secret".toCharArray()
        var bytesProcessed = 0L
        val callbacks =
            object : CryptOperationCallbacks {
                override fun isCancellationRequested(): Boolean = bytesProcessed > 0

                override fun onFileStarted(name: String) = Unit

                override fun onBytesProcessed(bytes: Long) {
                    bytesProcessed += bytes
                }
            }

        val error =
            runCatching {
                CryptUtil(
                    context,
                    HybridFileParcelable(sourceFile.absolutePath).apply {
                        setSize(sourceFile.length())
                    },
                    ArrayList(),
                    encryptedFile.absolutePath,
                    true,
                    credential,
                    callbacks,
                )
            }.exceptionOrNull()

        assertTrue(error is CancellationException)
        assertTrue(bytesProcessed > 0)
        assertFalse(encryptedFile.exists())
        assertArrayEquals(CharArray("secret".length), credential)
        directory.deleteRecursively()
    }

    @Test
    fun incorrectPasswordIsReportedAndCredentialIsCleared() =
        runBlocking {
            val directory = File(context.cacheDir, "crypto-failure-test").apply { mkdirs() }
            val sourceFile = File(directory, "plain.txt").apply { writeText("test contents") }
            val encryptedFile = File(directory, "plain.txt.aes")
            val outputDirectory = File(directory, "output").apply { mkdirs() }
            val reporter = RecordingProgressReporter()
            val runner = CryptOperationRunner(context, reporter, NoCancellationChecker)
            runner.encrypt(
                EncryptRequest(
                    sourcePath = sourceFile.absolutePath,
                    targetPath = encryptedFile.absolutePath,
                    openMode = OpenMode.FILE,
                    aesCryptMode = true,
                    credentialReference = "credential-reference",
                    source = sourceFile.toOperationSource(),
                ),
                "correct".toCharArray(),
            )
            val wrongCredential = "incorrect".toCharArray()

            val error =
                runCatching {
                    runner.decrypt(
                        DecryptRequest(
                            sourcePath = encryptedFile.absolutePath,
                            targetPath = outputDirectory.absolutePath,
                            openMode = OpenMode.FILE,
                            credentialReference = "credential-reference",
                            source = encryptedFile.toOperationSource(),
                        ),
                        wrongCredential,
                    )
                }.exceptionOrNull()

            assertTrue(error is com.amaze.filemanager.utils.AESCrypt.DecryptFailureException)
            assertArrayEquals(CharArray("incorrect".length), wrongCredential)
            assertFalse(File(outputDirectory, sourceFile.name).exists())
            directory.deleteRecursively()
            Unit
        }

    private fun File.toOperationSource(): OperationSource =
        OperationSource(
            path = absolutePath,
            openMode = OpenMode.FILE,
            name = name,
            size = length(),
            lastModified = lastModified(),
            isDirectory = isDirectory,
        )

    private object NoCancellationChecker : OperationCancellationChecker {
        override suspend fun isCancellationRequested(): Boolean = false

        override suspend fun throwIfCancellationRequested() = Unit
    }

    private class RecordingProgressReporter : OperationProgressReporter {
        var latestProgress: OperationProgress? = null
            private set

        override suspend fun report(
            progress: OperationProgress,
            finalUpdate: Boolean,
        ) {
            latestProgress = progress
        }

        override suspend fun markStalled() = Unit

        override suspend fun markResumed() = Unit

        override fun stopMonitoring() = Unit
    }
}

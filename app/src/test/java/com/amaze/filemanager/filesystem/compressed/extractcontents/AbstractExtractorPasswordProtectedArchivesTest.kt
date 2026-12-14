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

package com.amaze.filemanager.filesystem.compressed.extractcontents

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.fileoperations.filesystem.compressed.ArchivePasswordCache
import com.amaze.filemanager.fileoperations.utils.UpdatePosition
import org.junit.Assert
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

abstract class AbstractExtractorPasswordProtectedArchivesTest : AbstractArchiveExtractorTest() {
    @Test
    fun operationPasswordIsIndependentOfCachedPassword() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val output = File(context.cacheDir, "extract-operation-password")
        val password = "123456".toCharArray()
        val listener =
            object : Extractor.OnUpdate {
                override fun onStart(
                    totalBytes: Long,
                    firstEntryName: String,
                ) = Unit

                override fun onUpdate(entryPath: String) = Unit

                override fun onFinish() = Unit

                override fun isCancelled(): Boolean = false
            }

        fun newExtractor(): Extractor =
            extractorClass().getConstructor(
                Context::class.java,
                String::class.java,
                String::class.java,
                Extractor.OnUpdate::class.java,
                UpdatePosition::class.java,
            ).newInstance(context, archiveFile.absolutePath, output.absolutePath, listener, UpdatePosition { })

        try {
            ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "123456"
            val withoutPassword = newExtractor().apply { setOperationPassword(null) }
            val error = runCatching { withoutPassword.extractEverything() }.exceptionOrNull()
            assertTrue(error is IOException)

            ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "incorrect"
            val withPassword = newExtractor().apply { setOperationPassword(password) }
            withPassword.extractEverything()
            assertTrue(File(output, "test-archive/1/8").isFile)
        } finally {
            password.fill('\u0000')
            output.deleteRecursively()
        }
    }

    /**
     * Test extract files without password.
     */
    @Test(expected = IOException::class)
    @Throws(Exception::class)
    fun testExtractFilesWithoutPassword() {
        ArchivePasswordCache.getInstance().clear()
        try {
            doTestExtractFiles()
        } catch (e: IOException) {
            assertExceptionIsExpected(e)
            throw e
        }
    }

    /**
     * Test extract fils with wrong password.
     */
    @Test(expected = IOException::class)
    @Throws(Exception::class)
    fun testExtractFilesWithWrongPassword() {
        ArchivePasswordCache.getInstance().clear()
        ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "abcdef"
        try {
            doTestExtractFiles()
        } catch (e: IOException) {
            e.printStackTrace()
            assertExceptionIsExpected(e)
            throw e
        }
    }

    /**
     * Test extract files with repeatedly wrong password.
     */
    @Test(expected = IOException::class)
    @Throws(Exception::class)
    fun testExtractFilesWithRepeatedWrongPassword() {
        ArchivePasswordCache.getInstance().clear()
        ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "abcdef"
        try {
            doTestExtractFiles()
        } catch (e: IOException) {
            assertExceptionIsExpected(e)
            throw e
        }
        ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "pqrstuv"
        try {
            doTestExtractFiles()
        } catch (e: IOException) {
            assertExceptionIsExpected(e)
            throw e
        }
    }

    @Test
    @Throws(Exception::class)
    override fun testExtractFiles() {
        ArchivePasswordCache.getInstance()[archiveFile.absolutePath] = "123456"
        doTestExtractFiles()
    }

    override val archiveFile: File
        get() =
            File(
                Environment.getExternalStorageDirectory(),
                "test-archive-encrypted.$archiveType",
            )

    protected abstract fun expectedRootExceptionClass(): Array<Class<*>>

    @Throws(IOException::class)
    protected fun assertExceptionIsExpected(e: IOException) {
        for (c in expectedRootExceptionClass()) {
            if (
                if (e.cause != null) {
                    c.isAssignableFrom(e.cause!!.javaClass)
                } else {
                    c.isAssignableFrom(e.javaClass)
                }
            ) {
                return
            }
        }
        Assert.fail("Exception verification failed.")
        throw e
    }
}

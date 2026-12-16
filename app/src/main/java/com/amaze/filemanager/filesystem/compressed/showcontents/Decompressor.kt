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

package com.amaze.filemanager.filesystem.compressed.showcontents

import android.content.Context
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.asynchronous.asynctasks.compress.CompressedHelperCallable
import com.amaze.filemanager.asynchronous.work.ExtractOperationScheduler
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.filesystem.compressed.CompressedHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.File

/** @author Emmanuel on 20/11/2017, at 17:14.
 */
abstract class Decompressor(protected var context: Context) {
    lateinit var filePath: String

    /**
     * Separator must be "/"
     *
     * @param path end with "/" if it is a directory, does not if it's a file
     */
    abstract fun changePath(
        path: String,
        addGoBackItem: Boolean,
    ): CompressedHelperCallable

    /** Decompress a file somewhere  */
    fun decompress(whereToDecompress: String) {
        val applicationContext = context.applicationContext
        val archive = File(filePath)
        val destination =
            if (filePath == whereToDecompress) {
                archive.parentFile
            } else {
                File(whereToDecompress)
            }
        if (destination == null) {
            log.error("Unable to determine extraction destination")
            AppConfig.toast(applicationContext, R.string.error_cant_decompress_that_file)
            return
        }
        val request =
            ExtractRequest(
                archivePath = filePath,
                selectedEntries = emptyList(),
                outputDirectory = File(destination, CompressedHelper.getFileName(archive.name)).path,
                overwriteExisting = true,
            )
        scope.launch {
            try {
                ExtractOperationScheduler.create(applicationContext).enqueue(request, null, archive.name)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                log.error("Unable to schedule archive extraction ({})", exception.javaClass.simpleName)
                AppConfig.toast(applicationContext, R.string.error_cant_decompress_that_file)
            }
        }
    }

    /**
     * Decompress files or dirs inside the compressed file.
     *
     * @param subDirectories separator is "/", ended with "/" if it is a directory, does not if it's a
     * file
     */
    fun decompress(
        whereToDecompress: String,
        subDirectories: Array<String?>,
        deleteArchiveAfterCompletion: Boolean = false,
        onScheduled: (String) -> Unit = {},
    ) {
        val archive = File(filePath)
        val destination =
            if (filePath == whereToDecompress) {
                archive.parentFile
            } else {
                File(whereToDecompress)
            }
        if (destination == null) {
            log.error("Unable to determine extraction destination")
            AppConfig.toast(context.applicationContext, R.string.error_cant_decompress_that_file)
            return
        }
        val request =
            ExtractRequest(
                archivePath = filePath,
                selectedEntries = subDirectories.filterNotNull().map(::realRelativeDirectory),
                outputDirectory = File(destination, CompressedHelper.getFileName(archive.name)).path,
                overwriteExisting = true,
                deleteArchiveAfterCompletion = deleteArchiveAfterCompletion,
            )
        val applicationContext = context.applicationContext
        scope.launch {
            try {
                onScheduled(
                    ExtractOperationScheduler.create(applicationContext).enqueue(request, null, archive.name),
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                log.error("Unable to schedule selected archive extraction ({})", exception.javaClass.simpleName)
                AppConfig.toast(applicationContext, R.string.error_cant_decompress_that_file)
            }
        }
    }

    /** Get the real relative directory path (useful if you converted the separator or something)  */
    protected open fun realRelativeDirectory(dir: String): String {
        return dir
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val log = LoggerFactory.getLogger(Decompressor::class.java)
    }
}

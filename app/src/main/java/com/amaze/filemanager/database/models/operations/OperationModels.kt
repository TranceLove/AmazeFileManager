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

package com.amaze.filemanager.database.models.operations

import com.amaze.filemanager.fileoperations.filesystem.OpenMode

enum class OperationType {
    COPY,
    MOVE,
    ENCRYPT,
    DECRYPT,
    EXTRACT,
    ZIP,
}

enum class OperationState {
    QUEUED,
    RUNNING,
    PAUSED_OR_STALLED,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    ;

    val isTerminal: Boolean
        get() = this == SUCCEEDED || this == FAILED || this == CANCELLED
}

enum class ConflictSetting {
    ASK,
    OVERWRITE,
    SKIP,
    RENAME,
}

object ExtractPasswordFailure {
    const val REQUIRED = "extract_password_required"
    const val DISMISSED = "extract_password_dismissed"
    private const val RETRIED_PREFIX = "extract_password_retried:"

    fun retriedWith(operationId: String): String = "$RETRIED_PREFIX$operationId"

    fun retryOperationId(failureCode: String?): String? =
        failureCode
            ?.takeIf { it.startsWith(RETRIED_PREFIX) }
            ?.removePrefix(RETRIED_PREFIX)
            ?.takeIf(String::isNotBlank)
}

data class OperationSource(
    val path: String,
    val openMode: OpenMode,
    val name: String,
    val size: Long,
    val lastModified: Long,
    val isDirectory: Boolean,
) {
    fun validate() {
        require(path.isNotBlank()) { "A source path is required." }
        require(name.isNotBlank()) { "A source name is required." }
        require(size >= 0) { "Source size must not be negative." }
    }
}

sealed interface OperationRequest {
    val type: OperationType

    fun validate()
}

data class CopyRequest(
    val sourcePaths: List<String>,
    val targetPath: String,
    val move: Boolean,
    val openMode: OpenMode,
    val rootExplorer: Boolean,
    val conflictSetting: ConflictSetting = ConflictSetting.ASK,
    val sources: List<OperationSource> = emptyList(),
) : OperationRequest {
    override val type
        get() = if (move) OperationType.MOVE else OperationType.COPY

    override fun validate() {
        require(sourcePaths.isNotEmpty()) { "At least one source is required." }
        require(sourcePaths.all(String::isNotBlank)) { "Source paths must not be blank." }
        require(targetPath.isNotBlank()) { "A target path is required." }
        require(sources.isEmpty() || sources.size == sourcePaths.size) {
            "Source details must match the source path list."
        }
        sources.forEachIndexed { index, source ->
            source.validate()
            require(source.path == sourcePaths[index]) {
                "Source details must follow the source path order."
            }
        }
    }
}

data class EncryptRequest(
    val sourcePath: String,
    val targetPath: String,
    val openMode: OpenMode,
    val aesCryptMode: Boolean,
    val credentialReference: String,
    val source: OperationSource? = null,
) : OperationRequest {
    override val type = OperationType.ENCRYPT

    override fun validate() {
        require(sourcePath.isNotBlank()) { "A source path is required." }
        require(targetPath.isNotBlank()) { "A target path is required." }
        require(credentialReference.isNotBlank()) { "A credential reference is required." }
        source?.let {
            it.validate()
            require(it.path == sourcePath) { "Source metadata must match the source path." }
        }
    }
}

data class DecryptRequest(
    val sourcePath: String,
    val targetPath: String,
    val openMode: OpenMode,
    val credentialReference: String? = null,
    val source: OperationSource? = null,
) : OperationRequest {
    override val type = OperationType.DECRYPT

    override fun validate() {
        require(sourcePath.isNotBlank()) { "A source path is required." }
        require(targetPath.isNotBlank()) { "A target path is required." }
        require(credentialReference == null || credentialReference.isNotBlank()) {
            "A credential reference must not be blank."
        }
        source?.let {
            it.validate()
            require(it.path == sourcePath) { "Source metadata must match the source path." }
        }
    }
}

data class ExtractRequest(
    val archivePath: String,
    val selectedEntries: List<String>,
    val outputDirectory: String,
    val overwriteExisting: Boolean,
    val credentialReference: String? = null,
    val retryingAfterPasswordFailure: Boolean = false,
    val deleteArchiveAfterCompletion: Boolean = false,
    val deleteOutputAfterCompletion: Boolean = false,
) : OperationRequest {
    override val type = OperationType.EXTRACT

    override fun validate() {
        require(archivePath.isNotBlank()) { "An archive path is required." }
        require(selectedEntries.all(String::isNotBlank)) { "Selected entries must not be blank." }
        require(outputDirectory.isNotBlank()) { "An output directory is required." }
        require(credentialReference == null || credentialReference.isNotBlank()) {
            "A credential reference must not be blank."
        }
    }
}

data class ZipRequest(
    val sourcePaths: List<String>,
    val outputArchivePath: String,
    val compressionLevel: Int? = null,
) : OperationRequest {
    override val type = OperationType.ZIP

    override fun validate() {
        require(sourcePaths.isNotEmpty()) { "At least one source is required." }
        require(sourcePaths.all(String::isNotBlank)) { "Source paths must not be blank." }
        require(outputArchivePath.isNotBlank()) { "An output archive path is required." }
        require(compressionLevel == null || compressionLevel in 0..9) {
            "Compression level must be between 0 and 9."
        }
    }
}

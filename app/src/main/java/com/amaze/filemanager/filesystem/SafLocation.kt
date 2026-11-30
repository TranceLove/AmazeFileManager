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

package com.amaze.filemanager.filesystem

import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract

/**
 * A location in a saved SAF tree. The document URI is always rebuilt using the tree URI so that
 * identical child names from different providers cannot resolve against the wrong root.
 */
data class SafLocation(
    val connectionId: Long,
    val treeUri: Uri,
    val documentUri: Uri,
) {
    init {
        require(treeUri.scheme == "content") { "SAF tree URI must use the content scheme" }
        require(treeUri.authority == documentUri.authority) {
            "SAF tree and document authorities must match"
        }
    }

    val documentId: String
        get() = DocumentsContract.getDocumentId(documentUri)

    fun child(childDocumentUri: Uri): SafLocation = fromDocumentUri(connectionId, treeUri, childDocumentUri)

    fun toBundle(): Bundle =
        Bundle().apply {
            putLong(KEY_CONNECTION_ID, connectionId)
            putString(KEY_TREE_URI, treeUri.toString())
            putString(KEY_DOCUMENT_URI, documentUri.toString())
        }

    companion object {
        private const val KEY_CONNECTION_ID = "saf_connection_id"
        private const val KEY_TREE_URI = "saf_tree_uri"
        private const val KEY_DOCUMENT_URI = "saf_document_uri"

        fun root(
            connectionId: Long,
            treeUri: Uri,
        ): SafLocation {
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            return fromDocumentId(connectionId, treeUri, treeDocumentId)
        }

        fun fromDocumentId(
            connectionId: Long,
            treeUri: Uri,
            documentId: String,
        ): SafLocation =
            SafLocation(
                connectionId,
                treeUri,
                DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId),
            )

        fun fromDocumentUri(
            connectionId: Long,
            treeUri: Uri,
            documentUri: Uri,
        ): SafLocation {
            val documentId = DocumentsContract.getDocumentId(documentUri)
            return fromDocumentId(connectionId, treeUri, documentId)
        }

        fun fromBundle(bundle: Bundle): SafLocation {
            val treeUri =
                requireNotNull(bundle.getString(KEY_TREE_URI)) { "Missing SAF tree URI" }
                    .let(Uri::parse)
            val documentUri =
                requireNotNull(bundle.getString(KEY_DOCUMENT_URI)) { "Missing SAF document URI" }
                    .let(Uri::parse)
            return SafLocation(
                bundle.getLong(KEY_CONNECTION_ID),
                treeUri,
                documentUri,
            )
        }
    }
}

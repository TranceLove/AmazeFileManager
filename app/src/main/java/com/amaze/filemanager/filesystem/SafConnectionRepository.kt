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

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.net.Uri
import com.amaze.filemanager.database.UtilitiesDatabase
import com.amaze.filemanager.database.models.utilities.SafConnection

class SafConnectionRepository(
    private val context: Context,
    private val database: UtilitiesDatabase,
) {
    private val resolver = context.contentResolver

    fun list(): List<SafConnection> = database.safConnectionDao().list()

    fun addFromPicker(
        uri: Uri,
        displayName: String,
        resultFlags: Int,
    ): SafConnection {
        require(uri.scheme == "content") { "SAF connection must be a content URI" }
        val treeUri = uri.toString()
        database.safConnectionDao().findByTreeUri(treeUri)?.let { return it }

        val requestedModes = resultFlags and PERSISTABLE_PERMISSION_FLAGS
        require(requestedModes != 0) { "Picker result did not grant persistable access" }
        val hadPermission = persistedPermissionFlags(uri) != 0
        resolver.takePersistableUriPermission(uri, requestedModes)
        val connection =
            SafConnection(
                displayName = displayName,
                treeUri = treeUri,
                providerAuthority = uri.authority,
                providerLabel = providerLabel(uri.authority),
            )
        val id =
            try {
                database.safConnectionDao().insert(connection)
            } catch (exception: SQLException) {
                if (!hadPermission) {
                    releasePersistedPermission(uri)
                }
                throw exception
            }
        if (id == -1L) {
            if (!hadPermission) {
                releasePersistedPermission(uri)
            }
            throw IllegalStateException("SAF connection already exists")
        }
        return connection.copy(id = id)
    }

    fun rename(
        id: Long,
        displayName: String,
    ) {
        val connection = requireNotNull(database.safConnectionDao().findById(id))
        database.safConnectionDao().update(connection.copy(displayName = displayName))
    }

    fun setSidebarVisibility(
        id: Long,
        showInSidebar: Boolean,
    ) {
        val connection = requireNotNull(database.safConnectionDao().findById(id))
        database.safConnectionDao().update(connection.copy(showInSidebar = showInSidebar))
    }

    fun remove(id: Long) {
        val connection = requireNotNull(database.safConnectionDao().findById(id))
        database.safConnectionDao().deleteById(id)
        releasePersistedPermission(Uri.parse(connection.treeUri))
    }

    fun isGrantPresent(connection: SafConnection): Boolean = persistedPermissionFlags(Uri.parse(connection.treeUri)) != 0

    private fun persistedPermissionFlags(uri: Uri): Int =
        resolver.persistedUriPermissions
            .firstOrNull { it.uri == uri }
            ?.let { permission ->
                (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            } ?: 0

    private fun releasePersistedPermission(uri: Uri) {
        val modes = persistedPermissionFlags(uri)
        if (modes != 0) {
            resolver.releasePersistableUriPermission(uri, modes)
        }
    }

    private fun providerLabel(authority: String?): String? =
        authority?.let {
            try {
                context.packageManager
                    .resolveContentProvider(it, PackageManager.GET_META_DATA)
                    ?.loadLabel(context.packageManager)
                    ?.toString()
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }

    private companion object {
        const val PERSISTABLE_PERMISSION_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

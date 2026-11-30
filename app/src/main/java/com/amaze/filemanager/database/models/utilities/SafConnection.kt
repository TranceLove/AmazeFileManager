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

package com.amaze.filemanager.database.models.utilities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.amaze.filemanager.database.UtilitiesDatabase

@Entity(
    tableName = UtilitiesDatabase.TABLE_SAF_CONNECTIONS,
    indices = [
        Index(
            value = [UtilitiesDatabase.COLUMN_TREE_URI],
            unique = true,
        ),
    ],
)
data class SafConnection(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_ID)
    val id: Long = 0,
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_NAME)
    val displayName: String,
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_TREE_URI)
    val treeUri: String,
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_PROVIDER_AUTHORITY)
    val providerAuthority: String?,
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_PROVIDER_LABEL)
    val providerLabel: String?,
    @ColumnInfo(name = UtilitiesDatabase.COLUMN_SHOW_IN_SIDEBAR)
    val showInSidebar: Boolean = true,
)

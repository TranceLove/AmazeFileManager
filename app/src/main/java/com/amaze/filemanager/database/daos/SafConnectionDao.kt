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

package com.amaze.filemanager.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.amaze.filemanager.database.UtilitiesDatabase
import com.amaze.filemanager.database.models.utilities.SafConnection

@Dao
interface SafConnectionDao {
    @Query("SELECT * FROM ${UtilitiesDatabase.TABLE_SAF_CONNECTIONS} ORDER BY ${UtilitiesDatabase.COLUMN_ID}")
    fun list(): List<SafConnection>

    @Query(
        "SELECT * FROM ${UtilitiesDatabase.TABLE_SAF_CONNECTIONS} " +
            "WHERE ${UtilitiesDatabase.COLUMN_ID} = :id",
    )
    fun findById(id: Long): SafConnection?

    @Query(
        "SELECT * FROM ${UtilitiesDatabase.TABLE_SAF_CONNECTIONS} " +
            "WHERE ${UtilitiesDatabase.COLUMN_TREE_URI} = :treeUri",
    )
    fun findByTreeUri(treeUri: String): SafConnection?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(connection: SafConnection): Long

    @Update
    fun update(connection: SafConnection)

    @Query(
        "DELETE FROM ${UtilitiesDatabase.TABLE_SAF_CONNECTIONS} " +
            "WHERE ${UtilitiesDatabase.COLUMN_ID} = :id",
    )
    fun deleteById(id: Long)
}

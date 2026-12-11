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

package com.amaze.filemanager.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.amaze.filemanager.database.daos.OperationDao
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationNotificationSequenceEntity
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity
import com.amaze.filemanager.database.models.operations.OperationRequestEntity
import com.amaze.filemanager.database.typeconverters.OperationTypeConverters

@Database(
    entities = [
        OperationEntity::class,
        OperationRequestEntity::class,
        OperationProgressSampleEntity::class,
        OperationNotificationSequenceEntity::class,
    ],
    version = 1,
)
@TypeConverters(OperationTypeConverters::class)
abstract class OperationDatabase : RoomDatabase() {
    abstract fun operationDao(): OperationDao

    companion object {
        private const val DATABASE_NAME = "operations.db"

        @Volatile
        private var instance: OperationDatabase? = null

        @JvmStatic
        fun initialize(context: Context): OperationDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    OperationDatabase::class.java,
                    DATABASE_NAME,
                ).build().also { instance = it }
            }
    }
}

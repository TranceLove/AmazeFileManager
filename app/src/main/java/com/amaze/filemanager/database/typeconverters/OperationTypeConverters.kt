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

package com.amaze.filemanager.database.typeconverters

import androidx.room.TypeConverter
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType

class OperationTypeConverters {
    @TypeConverter
    fun operationTypeToString(type: OperationType): String = type.name

    @TypeConverter
    fun stringToOperationType(value: String): OperationType = OperationType.valueOf(value)

    @TypeConverter
    fun operationStateToString(state: OperationState): String = state.name

    @TypeConverter
    fun stringToOperationState(value: String): OperationState = OperationState.valueOf(value)
}

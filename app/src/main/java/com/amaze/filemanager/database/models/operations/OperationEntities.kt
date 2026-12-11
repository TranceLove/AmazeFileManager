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

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "file_operations",
    indices = [
        Index(value = ["work_id"], unique = true),
        Index(value = ["state", "created_at"]),
        Index(value = ["notification_id"], unique = true),
    ],
)
data class OperationEntity(
    @PrimaryKey
    @ColumnInfo(name = "operation_id")
    val operationId: String,
    @ColumnInfo(name = "work_id")
    val workId: String?,
    val type: OperationType,
    val state: OperationState,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "started_at")
    val startedAt: Long?,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
    @ColumnInfo(name = "finished_at")
    val finishedAt: Long?,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "notification_id")
    val notificationId: Int,
    @ColumnInfo(name = "items_total")
    val itemsTotal: Long?,
    @ColumnInfo(name = "items_completed")
    val itemsCompleted: Long,
    @ColumnInfo(name = "bytes_total")
    val bytesTotal: Long?,
    @ColumnInfo(name = "bytes_completed")
    val bytesCompleted: Long,
    @ColumnInfo(name = "failure_code")
    val failureCode: String?,
    @ColumnInfo(name = "failure_summary")
    val failureSummary: String?,
    @ColumnInfo(name = "failed_items_json")
    val failedItemsJson: String?,
    @ColumnInfo(name = "cancellation_requested")
    val cancellationRequested: Boolean,
)

@Entity(
    tableName = "operation_requests",
    foreignKeys = [
        ForeignKey(
            entity = OperationEntity::class,
            parentColumns = ["operation_id"],
            childColumns = ["operation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class OperationRequestEntity(
    @PrimaryKey
    @ColumnInfo(name = "operation_id")
    val operationId: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
)

@Entity(
    tableName = "operation_progress_samples",
    primaryKeys = ["operation_id", "sampled_at"],
    foreignKeys = [
        ForeignKey(
            entity = OperationEntity::class,
            parentColumns = ["operation_id"],
            childColumns = ["operation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["operation_id", "sampled_at"])],
)
data class OperationProgressSampleEntity(
    @ColumnInfo(name = "operation_id")
    val operationId: String,
    @ColumnInfo(name = "sampled_at")
    val sampledAt: Long,
    @ColumnInfo(name = "items_total")
    val itemsTotal: Long?,
    @ColumnInfo(name = "items_completed")
    val itemsCompleted: Long,
    @ColumnInfo(name = "bytes_total")
    val bytesTotal: Long?,
    @ColumnInfo(name = "bytes_completed")
    val bytesCompleted: Long,
    @ColumnInfo(name = "current_item")
    val currentItem: String?,
)

@Entity(tableName = "operation_notification_sequence")
data class OperationNotificationSequenceEntity(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "next_notification_id")
    val nextNotificationId: Int = FIRST_NOTIFICATION_ID,
) {
    companion object {
        const val SINGLETON_ID = 1
        const val FIRST_NOTIFICATION_ID = 1000
    }
}

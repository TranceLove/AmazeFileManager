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
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationNotificationSequenceEntity
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity
import com.amaze.filemanager.database.models.operations.OperationRequestEntity
import com.amaze.filemanager.database.models.operations.OperationState
import io.reactivex.Flowable

@Dao
interface OperationDao {
    @Insert
    fun insertOperation(operation: OperationEntity): Long

    @Insert
    fun insertRequest(request: OperationRequestEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertProgressSample(sample: OperationProgressSampleEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun initializeNotificationSequence(sequence: OperationNotificationSequenceEntity): Long

    @Query("SELECT * FROM file_operations WHERE operation_id = :operationId")
    fun getOperation(operationId: String): OperationEntity?

    @Query("SELECT * FROM operation_requests WHERE operation_id = :operationId")
    fun getRequest(operationId: String): OperationRequestEntity?

    @Query("UPDATE operation_requests SET payload_json = :payloadJson WHERE operation_id = :operationId")
    fun updateRequestPayload(
        operationId: String,
        payloadJson: String,
    ): Int

    @Query("SELECT * FROM file_operations WHERE work_id = :workId")
    fun getOperationByWorkId(workId: String): OperationEntity?

    @Query(
        """
        SELECT * FROM file_operations
        WHERE state IN ('QUEUED', 'RUNNING', 'PAUSED_OR_STALLED')
            OR updated_at >= :retentionCutoff
        ORDER BY created_at DESC
        """,
    )
    fun observeProcessOperations(retentionCutoff: Long): Flowable<List<OperationEntity>>

    @Query("SELECT * FROM operation_progress_samples WHERE operation_id = :operationId ORDER BY sampled_at")
    fun observeProgressSamples(operationId: String): Flowable<List<OperationProgressSampleEntity>>

    @Query("SELECT * FROM operation_progress_samples WHERE operation_id = :operationId ORDER BY sampled_at")
    fun getProgressSamples(operationId: String): List<OperationProgressSampleEntity>

    @Query("SELECT next_notification_id FROM operation_notification_sequence WHERE id = :id")
    fun getNextNotificationId(id: Int): Int?

    @Query("UPDATE operation_notification_sequence SET next_notification_id = :nextId WHERE id = :id")
    fun advanceNotificationId(
        id: Int,
        nextId: Int,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET work_id = :workId, updated_at = :now
        WHERE operation_id = :operationId AND state = 'QUEUED' AND work_id IS NULL
        """,
    )
    fun attachWorkId(
        operationId: String,
        workId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET state = 'RUNNING', started_at = COALESCE(started_at, :now), updated_at = :now
        WHERE operation_id = :operationId AND work_id = :workId AND state = 'QUEUED'
        """,
    )
    fun claimQueuedOperation(
        operationId: String,
        workId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET items_total = :itemsTotal, items_completed = :itemsCompleted,
            bytes_total = :bytesTotal, bytes_completed = :bytesCompleted,
            updated_at = :now
        WHERE operation_id = :operationId AND state = 'RUNNING'
        """,
    )
    fun updateProgress(
        operationId: String,
        itemsTotal: Long?,
        itemsCompleted: Long,
        bytesTotal: Long?,
        bytesCompleted: Long,
        now: Long,
    ): Int

    @Query(
        """
        DELETE FROM operation_progress_samples
        WHERE operation_id = :operationId
            AND sampled_at NOT IN (
                SELECT sampled_at FROM operation_progress_samples
                WHERE operation_id = :operationId
                ORDER BY sampled_at DESC
                LIMIT :maxSamples
            )
        """,
    )
    fun pruneProgressSamples(
        operationId: String,
        maxSamples: Int,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET state = :state, updated_at = :now, finished_at = :finishedAt,
            failure_code = :failureCode, failure_summary = :failureSummary,
            failed_items_json = :failedItemsJson
        WHERE operation_id = :operationId
            AND state IN ('QUEUED', 'RUNNING', 'PAUSED_OR_STALLED')
        """,
    )
    fun finishOperation(
        operationId: String,
        state: OperationState,
        now: Long,
        finishedAt: Long,
        failureCode: String?,
        failureSummary: String?,
        failedItemsJson: String?,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET failure_code = :newCode, updated_at = :now
        WHERE operation_id = :operationId AND type = 'EXTRACT' AND state = 'FAILED'
            AND failure_code = :expectedCode
        """,
    )
    fun updateExtractPasswordFailure(
        operationId: String,
        expectedCode: String,
        newCode: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET state = 'PAUSED_OR_STALLED', updated_at = :now
        WHERE operation_id = :operationId AND state = 'RUNNING'
        """,
    )
    fun markStalled(
        operationId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET state = 'RUNNING', updated_at = :now
        WHERE operation_id = :operationId AND state = 'PAUSED_OR_STALLED'
        """,
    )
    fun markResumed(
        operationId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET cancellation_requested = 1,
            state = CASE WHEN state = 'QUEUED' THEN 'CANCELLED' ELSE state END,
            updated_at = :now,
            finished_at = CASE WHEN state = 'QUEUED' THEN :now ELSE finished_at END
        WHERE operation_id = :operationId
            AND state IN ('QUEUED', 'RUNNING', 'PAUSED_OR_STALLED')
        """,
    )
    fun requestCancellation(
        operationId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE file_operations
        SET state = 'CANCELLED', updated_at = :now, finished_at = :now,
            cancellation_requested = 1
        WHERE operation_id = :operationId
            AND state IN ('QUEUED', 'RUNNING', 'PAUSED_OR_STALLED')
        """,
    )
    fun markCancelled(
        operationId: String,
        now: Long,
    ): Int

    @Query("DELETE FROM file_operations WHERE state IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND updated_at < :retentionCutoff")
    fun pruneTerminalOperations(retentionCutoff: Long): Int
}

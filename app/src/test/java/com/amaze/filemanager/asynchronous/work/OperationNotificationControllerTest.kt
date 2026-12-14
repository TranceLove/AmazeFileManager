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

package com.amaze.filemanager.asynchronous.work

import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.R
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class OperationNotificationControllerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun foregroundNotificationUsesPersistentIdAndOperationSpecificCancelAction() {
        val first =
            OperationNotificationController(context, operation("first-operation", 1_000))
                .foregroundInfo()
        val second =
            OperationNotificationController(context, operation("second-operation", 1_001))
                .foregroundInfo()

        assertEquals(1_000, first.notificationId)
        assertEquals(1_001, second.notificationId)
        assertEquals("normalChannel", first.notification.channelId)
        assertEquals(1, first.notification.actions.size)
        assertNotEquals(
            first.notification.actions[0].actionIntent,
            second.notification.actions[0].actionIntent,
        )
    }

    @Test
    fun failureNotificationShowsSummaryAndUsesOperationNotificationId() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val operation = operation("failed-operation", 1_000)
        val summary = "Unable to write the archive."

        OperationNotificationController(context, operation).notifyFailure(summary)

        val posted = shadowOf(manager).activeNotifications.single()
        assertEquals(1_000, posted.id)
        assertEquals(
            context.getString(R.string.operation_unsuccesful),
            posted.notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE),
        )
        assertEquals(
            summary,
            posted.notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertTrue(posted.notification.flags and android.app.Notification.FLAG_AUTO_CANCEL != 0)
    }

    private fun operation(
        operationId: String,
        notificationId: Int,
    ) = OperationEntity(
        operationId = operationId,
        workId = null,
        type = OperationType.ZIP,
        state = OperationState.RUNNING,
        createdAt = 1L,
        startedAt = 1L,
        updatedAt = 1L,
        finishedAt = null,
        displayName = "archive.zip",
        notificationId = notificationId,
        itemsTotal = null,
        itemsCompleted = 0,
        bytesTotal = null,
        bytesCompleted = 0,
        failureCode = null,
        failureSummary = null,
        failedItemsJson = null,
        cancellationRequested = false,
    )
}

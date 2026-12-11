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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class WorkManagerWorkerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @After
    fun resetWorkerState() {
        ForegroundRecordingWorker.reset()
    }

    @Test
    fun workerRunsReportsProgressAndProvidesForegroundInfo() {
        ForegroundRecordingWorker.reset()
        val context = workManagerTestRule.context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context
                .getSystemService(NotificationManager::class.java)
                .createNotificationChannel(
                    NotificationChannel(
                        NOTIFICATION_CHANNEL_ID,
                        NOTIFICATION_CHANNEL_ID,
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
        }
        val operationId = UUID.randomUUID().toString()
        val request =
            OneTimeWorkRequestBuilder<ForegroundRecordingWorker>()
                .setInputData(workDataOf(OPERATION_ID_KEY to operationId))
                .build()

        workManagerTestRule.workManager.enqueue(request).result.get(10, TimeUnit.SECONDS)

        assertTrue(ForegroundRecordingWorker.progressReported.await(10, TimeUnit.SECONDS))
        val runningInfo =
            requireNotNull(
                workManagerTestRule.workManager
                    .getWorkInfoById(request.id)
                    .get(10, TimeUnit.SECONDS),
            )
        assertEquals(WorkInfo.State.RUNNING, runningInfo.state)
        assertEquals(1, runningInfo.progress.getInt(PROGRESS_KEY, 0))
        val foregroundInfo = requireNotNull(ForegroundRecordingWorker.foregroundInfo)
        assertEquals(NOTIFICATION_ID, foregroundInfo.notificationId)
        assertEquals(NOTIFICATION_CHANNEL_ID, foregroundInfo.notification.channelId)

        ForegroundRecordingWorker.allowCompletion.countDown()
        await().atMost(10, TimeUnit.SECONDS).until {
            workManagerTestRule.workManager
                .getWorkInfoById(request.id)
                .get(10, TimeUnit.SECONDS)
                ?.state == WorkInfo.State.SUCCEEDED
        }
        val workInfo =
            requireNotNull(
                workManagerTestRule.workManager
                    .getWorkInfoById(request.id)
                    .get(10, TimeUnit.SECONDS),
            )
        assertEquals(
            operationId,
            workInfo.outputData.getString(RECEIVED_OPERATION_ID_KEY),
        )
    }

    class ForegroundRecordingWorker(
        context: Context,
        parameters: WorkerParameters,
    ) : CoroutineWorker(context, parameters) {
        override suspend fun doWork(): Result {
            if (inputData.getString(OPERATION_ID_KEY).isNullOrBlank()) {
                return Result.failure()
            }
            val notification =
                NotificationCompat
                    .Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_info_details)
                    .build()
            val info = ForegroundInfo(NOTIFICATION_ID, notification)
            foregroundInfo = info
            setForeground(info)
            setProgress(workDataOf(PROGRESS_KEY to 1))
            progressReported.countDown()
            if (!allowCompletion.await(10, TimeUnit.SECONDS)) {
                return Result.failure()
            }
            return Result.success(
                workDataOf(RECEIVED_OPERATION_ID_KEY to inputData.getString(OPERATION_ID_KEY)),
            )
        }

        companion object {
            @Volatile
            var foregroundInfo: ForegroundInfo? = null
            lateinit var progressReported: CountDownLatch
            lateinit var allowCompletion: CountDownLatch

            fun reset() {
                foregroundInfo = null
                progressReported = CountDownLatch(1)
                allowCompletion = CountDownLatch(1)
            }
        }
    }

    companion object {
        private const val OPERATION_ID_KEY = "operation_id"
        private const val RECEIVED_OPERATION_ID_KEY = "received_operation_id"
        private const val PROGRESS_KEY = "progress"
        private const val NOTIFICATION_CHANNEL_ID = "work-test-channel"
        private const val NOTIFICATION_ID = 101
    }
}

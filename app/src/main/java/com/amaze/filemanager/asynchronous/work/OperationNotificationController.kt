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

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.ForegroundInfo
import com.amaze.filemanager.R
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.ui.activities.MainActivity
import com.amaze.filemanager.ui.notifications.NotificationConstants

class OperationNotificationController(
    context: Context,
    private val operation: OperationEntity,
) : OperationNotificationUpdater {
    private val applicationContext = context.applicationContext
    private val notificationManager = NotificationManagerCompat.from(applicationContext)
    private var progress = OperationProgress(null, 0, null, 0, null)
    private var stalled = false

    fun foregroundInfo(): ForegroundInfo {
        val notification = buildNotification()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                operation.notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(operation.notificationId, notification)
        }
    }

    override suspend fun updateProgress(progress: OperationProgress) {
        this.progress = progress
        notifyIfEnabled(buildNotification())
    }

    override suspend fun markStalled() {
        stalled = true
        notifyIfEnabled(buildNotification())
    }

    override suspend fun markResumed() {
        stalled = false
        notifyIfEnabled(buildNotification())
    }

    fun cancelNotification() {
        notificationManager.cancel(operation.notificationId)
    }

    fun notifyFailure(
        failureSummary: String,
        failedSources: List<OperationSource> = emptyList(),
    ) {
        require(failureSummary.isNotBlank()) { "Failure summary must not be blank." }
        val failedItems =
            ArrayList<HybridFileParcelable>().apply {
                failedSources.forEach { source ->
                    add(
                        HybridFileParcelable(
                            source.path,
                            null,
                            source.lastModified,
                            source.size,
                            source.isDirectory,
                        ).apply {
                            mode = source.openMode
                            name = source.name
                        },
                    )
                }
            }
        val contentIntent =
            if (failedItems.isEmpty()) {
                contentPendingIntent("failure")
            } else {
                val intent =
                    Intent(applicationContext, MainActivity::class.java)
                        .putParcelableArrayListExtra(
                            MainActivity.TAG_INTENT_FILTER_FAILED_OPS,
                            failedItems,
                        )
                        .setData(operationUri("failed"))
                PendingIntent.getActivity(
                    applicationContext,
                    operation.notificationId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val builder =
            NotificationCompat
                .Builder(applicationContext, NotificationConstants.CHANNEL_NORMAL_ID)
                .setSmallIcon(R.drawable.ic_folder_lock_open_white_36dp)
                .setContentTitle(applicationContext.getString(R.string.operation_unsuccesful))
                .setContentText(failureSummary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(failureSummary))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
        NotificationConstants.setMetadata(applicationContext, builder, NotificationConstants.TYPE_NORMAL)
        notifyIfEnabled(builder.build())
    }

    private fun notifyIfEnabled(notification: android.app.Notification) {
        if (notificationManager.areNotificationsEnabled()) {
            notificationManager.notify(operation.notificationId, notification)
        }
    }

    private fun buildNotification(): android.app.Notification {
        val smallView = RemoteViews(applicationContext.packageName, R.layout.notification_service_small)
        val bigView = RemoteViews(applicationContext.packageName, R.layout.notification_service_big)
        val itemName = progress.currentItem ?: applicationContext.getString(R.string.processing)
        val progressText = formatProgress()
        val percent = progressPercent()
        val indeterminate = stalled || percent == null

        smallView.setTextViewText(R.id.notification_service_textView_filename_small, itemName)
        smallView.setTextViewText(R.id.notification_service_textView_written_small, progressText)
        smallView.setProgressBar(
            R.id.notification_service_progressBar_small,
            100,
            percent ?: 0,
            indeterminate,
        )
        bigView.setTextViewText(R.id.notification_service_textView_filename_big, itemName)
        bigView.setTextViewText(R.id.notification_service_textView_written_big, progressText)
        bigView.setTextViewText(
            R.id.notification_service_textView_timeRemaining_big,
            applicationContext.getString(R.string.unknown),
        )
        bigView.setTextViewText(
            R.id.notification_service_textView_transferRate_big,
            applicationContext.getString(R.string.unknown),
        )
        bigView.setProgressBar(
            R.id.notification_service_progressBar_big,
            100,
            percent ?: 0,
            indeterminate,
        )

        val contentIntent = contentPendingIntent("view")
        val cancelIntent =
            Intent(applicationContext, OperationCancellationReceiver::class.java)
                .setAction(OperationCancellationReceiver.ACTION_CANCEL_OPERATION)
                .setData(operationUri("cancel"))
                .putExtra(OperationCancellationReceiver.EXTRA_OPERATION_ID, operation.operationId)
        val cancelPendingIntent =
            PendingIntent.getBroadcast(
                applicationContext,
                operation.notificationId,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val builder =
            NotificationCompat.Builder(applicationContext, NotificationConstants.CHANNEL_NORMAL_ID)
                .setSmallIcon(R.drawable.ic_folder_lock_open_white_36dp)
                .setContentIntent(contentIntent)
                .setCustomContentView(smallView)
                .setCustomBigContentView(bigView)
                .setCustomHeadsUpContentView(smallView)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .addAction(
                    R.drawable.ic_action_cancel_light,
                    applicationContext.getString(R.string.stop_ftp),
                    cancelPendingIntent,
                )
                .setContentTitle(operation.displayName)
                .setSubText(applicationContext.getString(operationTitle()))
                .setOngoing(true)
        NotificationConstants.setMetadata(applicationContext, builder, NotificationConstants.TYPE_NORMAL)
        return builder.build()
    }

    private fun contentPendingIntent(action: String): PendingIntent {
        val intent =
            Intent(applicationContext, MainActivity::class.java)
                .putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true)
                .putExtra(EXTRA_OPERATION_ID, operation.operationId)
                .setData(operationUri(action))
        return PendingIntent.getActivity(
            applicationContext,
            operation.notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun formatProgress(): String {
        val completed = Formatter.formatFileSize(applicationContext, progress.bytesCompleted)
        val total =
            progress.bytesTotal?.let { Formatter.formatFileSize(applicationContext, it) }
                ?: applicationContext.getString(R.string.unknown)
        return "$completed/$total"
    }

    private fun progressPercent(): Int? {
        val total = progress.bytesTotal ?: return null
        if (total <= 0) return null
        return ((progress.bytesCompleted.toDouble() / total) * 100).toInt().coerceIn(0, 100)
    }

    private fun operationUri(action: String) =
        android.net.Uri.Builder()
            .scheme("amaze")
            .authority("operation")
            .appendPath(action)
            .appendPath(operation.operationId)
            .build()

    private fun operationTitle(): Int =
        when (operation.type) {
            OperationType.COPY -> R.string.copying
            OperationType.MOVE -> R.string.moving
            OperationType.ENCRYPT -> R.string.crypt_encrypting
            OperationType.DECRYPT -> R.string.crypt_decrypting
            OperationType.EXTRACT -> R.string.extracting
            OperationType.ZIP -> R.string.compressing
        }

    companion object {
        const val EXTRA_OPERATION_ID = "com.amaze.filemanager.extra.OPERATION_ID"
    }
}

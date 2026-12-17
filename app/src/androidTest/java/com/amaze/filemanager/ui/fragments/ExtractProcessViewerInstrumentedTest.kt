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

package com.amaze.filemanager.ui.fragments

import android.content.Intent
import android.os.SystemClock
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.asynchronous.work.OperationNotificationController
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.test.StoragePermissionHelper
import com.amaze.filemanager.ui.activities.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ExtractProcessViewerInstrumentedTest {
    @Before
    fun grantManageStoragePermission() {
        StoragePermissionHelper.grantManageStoragePermission()
    }

    @Test
    fun extractionOperationShowsProgressAndFailureAfterRecreation(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val operationId =
                repository.createOperation(
                    ExtractRequest("/test/archive.zip", emptyList(), "/test/output", true),
                    "archive.zip",
                )
            try {
                val workId = java.util.UUID.randomUUID().toString()
                assertTrue(repository.attachWorkId(operationId, workId))
                assertTrue(repository.claimQueuedOperation(operationId, workId))
                val intent =
                    Intent(app, MainActivity::class.java)
                        .putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true)
                        .putExtra(OperationNotificationController.EXTRA_OPERATION_ID, operationId)
                ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                    waitForText(scenario, R.id.text_view_progress_type, app.getString(R.string.extracting))
                    waitForText(scenario, R.id.text_view_progress_file_name, "archive.zip")

                    assertTrue(
                        repository.finishOperation(
                            operationId,
                            OperationState.FAILED,
                            failureCode = "test_failure",
                            failureSummary = "Test extraction failure",
                        ),
                    )
                    waitForText(scenario, R.id.text_view_progress_file, "Test extraction failure")
                    scenario.recreate()
                    waitForText(scenario, R.id.text_view_progress_type, app.getString(R.string.operation_unsuccesful))
                    waitForText(scenario, R.id.text_view_progress_file, "Test extraction failure")
                }
            } finally {
                withContext(Dispatchers.IO) {
                    app.operationDatabase.openHelper.writableDatabase.execSQL(
                        "DELETE FROM file_operations WHERE operation_id = ?",
                        arrayOf(operationId),
                    )
                }
            }
        }

    @Test
    fun processViewerCancelsOnlySelectedExtractionOperation(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val unrelatedName = "other-${java.util.UUID.randomUUID()}.zip"
            val operationId =
                repository.createOperation(
                    ExtractRequest("/test/archive.zip", emptyList(), "/test/output", true),
                    "archive.zip",
                )
            val unrelatedOperationId =
                repository.createOperation(
                    ExtractRequest("/test/other.zip", emptyList(), "/test/output", true),
                    unrelatedName,
                )
            try {
                val workId = java.util.UUID.randomUUID().toString()
                val unrelatedWorkId = java.util.UUID.randomUUID().toString()
                assertTrue(repository.attachWorkId(operationId, workId))
                assertTrue(repository.attachWorkId(unrelatedOperationId, unrelatedWorkId))
                assertTrue(repository.claimQueuedOperation(operationId, workId))
                assertTrue(repository.claimQueuedOperation(unrelatedOperationId, unrelatedWorkId))
                val intent =
                    Intent(app, MainActivity::class.java)
                        .putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true)
                        .putExtra(OperationNotificationController.EXTRA_OPERATION_ID, operationId)
                ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                    waitForText(scenario, R.id.text_view_progress_type, app.getString(R.string.extracting))
                    onView(withId(R.id.delete_button)).perform(scrollTo(), click())
                    waitForCancellation(repository, operationId)
                    assertTrue(repository.getOperation(unrelatedOperationId)?.cancellationRequested == false)

                    onView(withId(R.id.operation_selector)).perform(scrollTo(), click())
                    onView(withText("$unrelatedName - ${app.getString(R.string.extracting)}")).perform(click())
                    waitForText(scenario, R.id.text_view_progress_file_name, unrelatedName)
                    scenario.recreate()
                    waitForText(scenario, R.id.text_view_progress_file_name, unrelatedName)
                    onView(withId(R.id.delete_button)).perform(scrollTo(), click())
                    waitForCancellation(repository, unrelatedOperationId)
                }
            } finally {
                withContext(Dispatchers.IO) {
                    listOf(operationId, unrelatedOperationId).forEach { id ->
                        app.operationDatabase.openHelper.writableDatabase.execSQL(
                            "DELETE FROM file_operations WHERE operation_id = ?",
                            arrayOf(id),
                        )
                    }
                }
            }
        }

    private suspend fun waitForCancellation(
        repository: OperationRepository,
        operationId: String,
    ) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            if (repository.getOperation(operationId)?.cancellationRequested == true) return
            SystemClock.sleep(POLL_MILLIS)
        }
        throw AssertionError("Cancellation was not requested for the selected extraction.")
    }

    private fun waitForText(
        scenario: ActivityScenario<MainActivity>,
        viewId: Int,
        expected: String,
    ) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        var actual: String? = null
        while (SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { activity ->
                actual = activity.findViewById<TextView>(viewId)?.text?.toString()
            }
            if (actual == expected) return
            SystemClock.sleep(POLL_MILLIS)
        }
        throw AssertionError("Expected '$expected' but found '$actual'")
    }

    private companion object {
        const val TIMEOUT_MILLIS = 15_000L
        const val POLL_MILLIS = 100L
    }
}

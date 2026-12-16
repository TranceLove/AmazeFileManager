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

import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.asynchronous.work.OperationNotificationController
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.filesystem.compressed.CompressedHelper
import com.amaze.filemanager.ui.activities.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.awaitility.Awaitility.await
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class ExtractPasswordPromptInstrumentedTest {
    @Test
    fun cancellingPasswordPromptDoesNotCreateAnotherAttemptAfterRecreation(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val displayName = "cancel-password-${System.nanoTime()}"
            val first = createPasswordFailure(repository, displayName, "/archive.zip", "/output")
            try {
                ActivityScenario.launch<MainActivity>(processIntent(app, first)).use { scenario ->
                    waitForPasswordDialog()
                    scenario.recreate()
                    waitForPasswordDialog()
                    onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                    waitForOperations(repository, displayName) {
                        it.singleOrNull()?.failureCode == ExtractPasswordFailure.DISMISSED
                    }
                    scenario.recreate()
                    onView(withId(R.id.singleedittext_input)).check(doesNotExist())
                    assertEquals(1, operations(repository, displayName).size)
                }
            } finally {
                cleanup(app, repository, displayName)
            }
        }

    @Test
    fun incorrectPasswordPromptsAgainAndCorrectPasswordStartsNewWorker(): Unit =
        runBlocking {
            val app = ApplicationProvider.getApplicationContext<AppConfig>()
            val repository = OperationRepository(app.operationDatabase)
            val directory = File(app.cacheDir, "prompt-test-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "content.txt").apply { writeText("archive content") }
            val archive = File(directory, "retry-password-${System.nanoTime()}.zip")
            val output = File(directory, CompressedHelper.getFileName(archive.name))
            val password = "archive-password".toCharArray()
            val displayName = archive.name
            try {
                ZipFile(archive, password).addFile(
                    source,
                    ZipParameters().apply {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                    },
                )
                val decompressor = requireNotNull(CompressedHelper.getCompressorInstance(app, archive))
                val intent = Intent(app, MainActivity::class.java).putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true)
                ActivityScenario.launch<MainActivity>(intent).use {
                    decompressor.decompress(archive.absolutePath)
                    waitForOperations(repository, displayName) { list ->
                        list.size == 1 && list.single().failureCode == ExtractPasswordFailure.REQUIRED
                    }
                    waitForPasswordDialog()
                    enterPassword("incorrect")
                    waitForOperations(repository, displayName) { list ->
                        list.size == 2 && list.any { it.failureCode == ExtractPasswordFailure.REQUIRED }
                    }
                    waitForPasswordDialog()
                    enterPassword("archive-password")
                    val results =
                        waitForOperations(repository, displayName) { list ->
                            list.size == 3 && list.any { it.state == OperationState.SUCCEEDED }
                        }
                    assertEquals(2, results.count { it.state == OperationState.FAILED })
                    assertEquals("archive content", File(output, source.name).readText())
                }
            } finally {
                password.fill('\u0000')
                cleanup(app, repository, displayName)
                assertTrue(directory.deleteRecursively())
            }
        }

    private suspend fun createPasswordFailure(
        repository: OperationRepository,
        displayName: String,
        archive: String,
        output: String,
    ): String {
        val id = repository.createOperation(ExtractRequest(archive, emptyList(), output, true), displayName)
        assertTrue(repository.finishOperation(id, OperationState.FAILED, ExtractPasswordFailure.REQUIRED))
        return id
    }

    private fun processIntent(
        app: AppConfig,
        operationId: String,
    ) = Intent(app, MainActivity::class.java)
        .putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true)
        .putExtra(OperationNotificationController.EXTRA_OPERATION_ID, operationId)

    private fun waitForPasswordDialog() {
        await().atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS).ignoreExceptions().untilAsserted {
            onView(withId(R.id.singleedittext_input)).inRoot(isDialog()).check(matches(isDisplayed()))
        }
    }

    private fun enterPassword(password: String) {
        onView(withId(R.id.singleedittext_input)).inRoot(isDialog()).perform(replaceText(password))
        onView(withText(R.string.ok)).inRoot(isDialog()).perform(click())
    }

    private fun operations(
        repository: OperationRepository,
        displayName: String,
    ): List<OperationEntity> = repository.observeProcessOperations(0).firstOrError().blockingGet().filter { it.displayName == displayName }

    private suspend fun waitForOperations(
        repository: OperationRepository,
        displayName: String,
        condition: (List<OperationEntity>) -> Boolean,
    ): List<OperationEntity> =
        withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)) {
            while (true) {
                val list = operations(repository, displayName)
                if (condition(list)) return@withTimeout list
                delay(POLL_MILLIS)
            }
            error("Unreachable")
        }

    private suspend fun cleanup(
        app: AppConfig,
        repository: OperationRepository,
        displayName: String,
    ) {
        val entries = operations(repository, displayName)
        assertFalse(entries.any { !it.state.isTerminal })
        entries.forEach {
            app.getSystemService(NotificationManager::class.java).cancel(it.notificationId)
            withContext(Dispatchers.IO) {
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(it.operationId),
                )
            }
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val POLL_MILLIS = 100L
    }
}

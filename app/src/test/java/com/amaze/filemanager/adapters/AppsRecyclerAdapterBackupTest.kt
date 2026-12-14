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

package com.amaze.filemanager.adapters

import android.os.Environment
import android.os.Looper
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.amaze.filemanager.R
import com.amaze.filemanager.adapters.data.AppDataParcelable
import com.amaze.filemanager.adapters.glide.AppsAdapterPreloadModel
import com.amaze.filemanager.adapters.holders.AppHolder
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.asynchronous.work.WorkManagerTestRule
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.ui.activities.AbstractMainActivityTestBase
import com.amaze.filemanager.ui.activities.MainActivity
import com.amaze.filemanager.ui.fragments.AdjustListViewForTv
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.InlineExecutorService
import org.robolectric.shadows.ShadowPausedAsyncTask
import org.robolectric.shadows.ShadowPopupMenu
import java.io.File

/**
 * Test the app manager's Backup action through the persistent copy worker.
 */
@Suppress("StringLiteralDuplication")
class AppsRecyclerAdapterBackupTest : AbstractMainActivityTestBase() {
    /** Own the synthetic APK inputs without touching installed packages. */
    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    private val sourceDirectory by lazy { tempFolder.newFolder("apks") }
    private val baseBytes = byteArrayOf(1, 4, 9, 16, 25)

    /**
     * Test Backup copies every split with its own name and original contents.
     */
    @Test
    fun testBackupIncludesBaseAndSplitApks() {
        val armBytes = byteArrayOf(2, 3, 5, 7)
        val localeBytes = byteArrayOf(11, 13, 17)
        val densityBytes = byteArrayOf(19, 23)
        val splits =
            listOf(
                createApk("split_config.arm64_v8a.apk", armBytes),
                createApk("split_config.en.apk", localeBytes),
                createApk("split_config.XXHDPI.APK", densityBytes),
            )

        backupAndVerify(
            splits,
            linkedMapOf(
                "Sample App_com.example.backup.apk" to baseBytes,
                "Sample App_com.example.backup_arm64_v8a.apk" to armBytes,
                "Sample App_com.example.backup_en.apk" to localeBytes,
                "Sample App_com.example.backup_xxhdpi.apk" to densityBytes,
            ),
        )
    }

    /**
     * Test an app without split metadata still backs up its base APK.
     */
    @Test
    fun testBackupWithNullSplitList() {
        backupAndVerify(
            null,
            mapOf("Sample App_com.example.backup.apk" to baseBytes),
        )
    }

    /**
     * Test an empty split list produces only the base APK backup.
     */
    @Test
    fun testBackupWithEmptySplitList() {
        backupAndVerify(
            emptyList(),
            mapOf("Sample App_com.example.backup.apk" to baseBytes),
        )
    }

    /**
     * Create synthetic APK input bytes without parsing or installing a package.
     */
    private fun createApk(
        name: String,
        bytes: ByteArray,
    ): File = File(sourceDirectory, name).apply { writeBytes(bytes) }

    /**
     * Exercise the actual menu action, including completion and source preservation.
     */
    private fun backupAndVerify(
        splitFiles: List<File>?,
        expectedOutputs: Map<String, ByteArray>,
    ) {
        val baseApk = createApk("base.apk", baseBytes)
        val sources = listOf(baseApk) + splitFiles.orEmpty()
        val sourceContents = sources.associateWith { it.readBytes() }
        val application = ApplicationProvider.getApplicationContext<AppConfig>()
        val backupDirectory = File(Environment.getExternalStorageDirectory(), "app_backup")
        assertFalse("The backup destination must be isolated for this test", backupDirectory.exists())
        ShadowPausedAsyncTask.overrideExecutor(InlineExecutorService())
        val scenario = ActivityScenario.launch(MainActivity::class.java)

        try {
            shadowOf(Looper.getMainLooper()).idle()
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { activity ->
                val data =
                    AppDataParcelable(
                        "Sample App",
                        baseApk.absolutePath,
                        splitFiles?.map { it.absolutePath },
                        "com.example.backup",
                        "",
                        "5 B",
                        baseApk.length(),
                        baseApk.lastModified(),
                        false,
                        null,
                    )
                clickBackup(activity, data)
            }

            runCopyAndVerify(
                backupDirectory,
                sources,
                expectedOutputs,
                sourceContents,
                application,
            )
        } finally {
            scenario.close()
            backupDirectory.deleteRecursively()
        }
    }

    private fun runCopyAndVerify(
        backupDirectory: File,
        sources: List<File>,
        expectedOutputs: Map<String, ByteArray>,
        sourceContents: Map<File, ByteArray>,
        application: AppConfig,
    ) {
        val repository = OperationRepository(application.operationDatabase)
        val sourcePaths = sources.map { it.absolutePath }
        val operation =
            runBlocking {
                withTimeout(WORK_TIMEOUT_MILLIS) {
                    while (true) {
                        val current =
                            repository
                                .observeProcessOperations(System.currentTimeMillis() - WORK_TIMEOUT_MILLIS)
                                .blockingFirst()
                                .firstOrNull {
                                    if (
                                        it.type != OperationType.COPY ||
                                        it.displayName != expectedOutputs.keys.first()
                                    ) {
                                        return@firstOrNull false
                                    }
                                    val request =
                                        repository.loadRequest(it.operationId) as? CopyRequest
                                    request?.let {
                                        it.targetPath == backupDirectory.path &&
                                            it.sourcePaths == sourcePaths
                                    } == true
                                }
                        if (current?.state?.isTerminal == true) return@withTimeout current
                        delay(WORK_POLL_MILLIS)
                    }
                    error("Unreachable")
                }
            }
        val request =
            runBlocking {
                repository.loadRequest(operation.operationId) as CopyRequest
            }

        assertEquals(OperationState.SUCCEEDED, operation.state)
        assertEquals(backupDirectory.path, request.targetPath)
        assertEquals(sourcePaths, request.sourcePaths)
        assertEquals(expectedOutputs.keys.toList(), request.sources.map { it.name })
        assertEquals(expectedOutputs.keys, backupDirectory.listFiles()?.map { it.name }?.toSet())
        expectedOutputs.forEach { (name, bytes) ->
            assertArrayEquals(name, bytes, File(backupDirectory, name).readBytes())
        }
        sourceContents.forEach { (file, bytes) ->
            assertTrue("Backup must retain source ${file.name}", file.isFile)
            assertArrayEquals(file.name, bytes, file.readBytes())
        }
    }

    /**
     * Bind a real adapter row and select its Backup menu item, retaining the emitted Intent.
     */
    private fun clickBackup(
        activity: MainActivity,
        data: AppDataParcelable,
    ) {
        val fragment = Fragment()
        activity.supportFragmentManager.beginTransaction().add(fragment, "backup-test").commitNow()
        val callback =
            object : AdjustListViewForTv<AppHolder> {
                /** No focus scrolling is needed when selecting the Backup menu. */
                override fun adjustListViewForTv(
                    viewHolder: AppHolder,
                    mainActivity: MainActivity,
                ) = Unit
            }
        val adapter =
            AppsRecyclerAdapter(
                fragment,
                mock(AppsAdapterPreloadModel::class.java),
                false,
                callback,
                mutableListOf(data),
            )
        val position =
            (0 until adapter.itemCount).first {
                adapter.getItemViewType(it) == AppsRecyclerAdapter.TYPE_ITEM
            }
        val parent = activity.findViewById<ViewGroup>(android.R.id.content)
        val holder = adapter.onCreateViewHolder(parent, AppsRecyclerAdapter.TYPE_ITEM) as AppHolder
        parent.addView(holder.itemView)
        adapter.onBindViewHolder(holder, position)
        assertTrue(holder.about.performClick())
        val popup = requireNotNull(ShadowPopupMenu.getLatestPopupMenu())
        assertTrue(popup.menu.performIdentifierAction(R.id.backup, 0))
    }

    companion object {
        private const val WORK_TIMEOUT_MILLIS = 10_000L
        private const val WORK_POLL_MILLIS = 25L
    }
}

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

import androidx.appcompat.widget.AppCompatEditText
import androidx.core.app.NotificationManagerCompat
import com.afollestad.materialdialogs.MaterialDialog
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.ui.activities.MainActivity
import com.amaze.filemanager.ui.dialogs.GeneralDialogCreation
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit

class ExtractPasswordPromptController(
    private val activity: MainActivity,
) {
    private val repository = OperationRepository((activity.application as AppConfig).operationDatabase)
    private var subscription: Disposable? = null
    private var dialog: MaterialDialog? = null
    private var shownOperationId: String? = null
    private var operations: List<OperationEntity> = emptyList()

    fun start() {
        if (subscription != null) return
        activeControllers.add(this)
        subscription =
            repository
                .observeProcessOperations(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(RETENTION_DAYS))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                    {
                        operations = it
                        showNext()
                    },
                    { error ->
                        log.error("Unable to observe extraction password failures ({})", error.javaClass.simpleName)
                        AppConfig.toast(activity, R.string.error)
                    },
                )
    }

    fun stop() {
        subscription?.dispose()
        subscription = null
        activeControllers.remove(this)
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        releaseShownOperation()
        operations = emptyList()
        activeControllers.toList().forEach { it.showNext() }
    }

    private fun showNext() {
        if (subscription == null || dialog != null || activity.isFinishing || activity.isDestroyed) return
        val operation =
            operations.firstOrNull {
                it.type == OperationType.EXTRACT &&
                    it.state == OperationState.FAILED &&
                    it.failureCode == ExtractPasswordFailure.REQUIRED &&
                    it.operationId !in pending &&
                    it.operationId !in handled &&
                    it.operationId !in shownOperations
            } ?: return
        if (!shownOperations.add(operation.operationId)) return
        shownOperationId = operation.operationId
        val shown =
            GeneralDialogCreation.showPasswordDialog(
                activity,
                activity,
                activity.appTheme,
                R.string.archive_password_prompt,
                R.string.authenticate_password,
                { passwordDialog, _ ->
                    val input = passwordDialog.view.findViewById<AppCompatEditText>(R.id.singleedittext_input)
                    val text = requireNotNull(input.text)
                    val password = CharArray(text.length) { text[it] }
                    text.clear()
                    passwordDialog.dismiss()
                    dialog = null
                    if (
                        !handle(operation) {
                            try {
                                ExtractOperationScheduler.create(activity).retry(operation.operationId, password)
                            } finally {
                                password.fill('\u0000')
                            }
                        }
                    ) {
                        password.fill('\u0000')
                    }
                    releaseShownOperation()
                },
                { passwordDialog, _ ->
                    passwordDialog.dismiss()
                    dialog = null
                    dismiss(operation)
                    releaseShownOperation()
                },
            )
        shown.setOnCancelListener {
            dialog = null
            dismiss(operation)
            releaseShownOperation()
        }
        dialog = shown
    }

    private fun dismiss(operation: OperationEntity) {
        handle(operation) {
            check(repository.dismissExtractPasswordFailure(operation.operationId)) {
                "The extraction password failure was already handled."
            }
            val request = repository.loadRequest(operation.operationId) as? ExtractRequest
            if (request?.deleteArchiveAfterCompletion == true) {
                val archive = File(request.archivePath)
                check(!archive.exists() || archive.delete()) {
                    "Unable to remove the temporary archive after dismissing its password prompt."
                }
            }
            if (request?.deleteOutputAfterCompletion == true) {
                val output = File(request.outputDirectory)
                check(!output.exists() || output.deleteRecursively()) {
                    "Unable to remove the temporary output after dismissing its password prompt."
                }
            }
        }
    }

    private fun releaseShownOperation() {
        shownOperationId?.let(shownOperations::remove)
        shownOperationId = null
    }

    private fun handle(
        operation: OperationEntity,
        action: suspend () -> Unit,
    ): Boolean {
        if (!pending.add(operation.operationId)) return false
        scope.launch {
            try {
                action()
                handled.add(operation.operationId)
                NotificationManagerCompat.from(activity).cancel(operation.notificationId)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                log.error("Unable to handle extraction password failure ({})", exception.javaClass.simpleName)
                AppConfig.toast(activity, R.string.error)
            } finally {
                pending.remove(operation.operationId)
                withContext(Dispatchers.Main) {
                    activeControllers.toList().forEach { it.showNext() }
                }
            }
        }
        return true
    }

    companion object {
        private const val RETENTION_DAYS = 7L
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val pending = Collections.synchronizedSet(mutableSetOf<String>())
        private val handled = Collections.synchronizedSet(mutableSetOf<String>())
        private val shownOperations = mutableSetOf<String>()
        private val activeControllers = mutableSetOf<ExtractPasswordPromptController>()
        private val log = LoggerFactory.getLogger(ExtractPasswordPromptController::class.java)
    }
}

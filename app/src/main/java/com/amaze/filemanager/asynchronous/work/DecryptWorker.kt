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
import androidx.work.WorkerParameters
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.OperationRequest
import com.amaze.filemanager.database.models.operations.OperationType
import kotlinx.coroutines.CancellationException

class DecryptWorker(
    context: Context,
    params: WorkerParameters,
) : CryptWorker(context, params) {
    override val operationType = OperationType.DECRYPT

    override suspend fun runCryptOperation(
        request: OperationRequest,
        credential: CharArray,
        progressReporter: OperationProgressReporter,
        operationId: String,
    ): CryptOperationResult {
        require(request is DecryptRequest) { "Stored decryption request is invalid." }
        return CryptOperationRunner(
            applicationContext,
            progressReporter,
            object : OperationCancellationChecker {
                override suspend fun isCancellationRequested(): Boolean = repository.isCancellationRequested(operationId)

                override suspend fun throwIfCancellationRequested() {
                    if (isCancellationRequested()) {
                        throw CancellationException("Crypto operation was cancelled.")
                    }
                }
            },
        ).decrypt(request, credential)
    }
}

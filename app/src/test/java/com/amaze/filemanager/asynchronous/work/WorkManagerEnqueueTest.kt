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

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class WorkManagerEnqueueTest {
    @Test
    fun enqueueWaitsForWorkManagerCompletionAndPropagatesFailure(): Unit =
        runBlocking {
            val workManager = mock(WorkManager::class.java)
            val operation = mock(Operation::class.java)
            val future = SettableFuture.create<Operation.State.SUCCESS>()
            val work = OneTimeWorkRequestBuilder<ZipWorker>().build()
            val failure = IllegalStateException("enqueue failed")
            `when`(operation.result).thenReturn(future)
            `when`(workManager.enqueueUniqueWork("test", ExistingWorkPolicy.KEEP, work)).thenReturn(operation)

            supervisorScope {
                val enqueue = async { workManager.enqueueOperation("test", work) }
                yield()
                assertFalse(enqueue.isCompleted)
                future.setException(failure)
                val result = runCatching { enqueue.await() }
                assertTrue(result.isFailure)
                assertTrue(result.exceptionOrNull() is IllegalStateException)
                assertEquals(failure.message, result.exceptionOrNull()?.message)
            }
        }
}

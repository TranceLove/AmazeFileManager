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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OperationExecutionGuardTest {
    @Test
    fun serializesOnlyMatchingOperationsAndReleasesCancelledWaiters(): Unit =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    OperationExecutionGuard.withOperation("one") { release.await() }
                }
            val cancelled =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    OperationExecutionGuard.withOperation("one") { error("Cancelled waiter must not enter") }
                }
            val next =
                async(start = CoroutineStart.UNDISPATCHED) {
                    OperationExecutionGuard.withOperation("one") { "next" }
                }
            assertFalse(next.isCompleted)
            assertEquals("independent", OperationExecutionGuard.withOperation("two") { "independent" })
            cancelled.cancelAndJoin()
            release.complete(Unit)
            first.join()
            assertEquals("next", withTimeout(5_000L) { next.await() })
        }
}

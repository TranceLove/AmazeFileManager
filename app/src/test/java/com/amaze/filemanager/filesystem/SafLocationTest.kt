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

package com.amaze.filemanager.filesystem

import android.net.Uri
import android.os.Build
import android.os.Build.VERSION_CODES.M
import android.os.Build.VERSION_CODES.P
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.amaze.filemanager.shadows.ShadowMultiDex
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(shadows = [ShadowMultiDex::class], sdk = [M, P, Build.VERSION_CODES.R])
class SafLocationTest {
    @Test
    fun rootAndChildrenKeepProviderIdentity() {
        val firstTree = Uri.parse("content://first.provider/tree/root%2Fwith%20spaces")
        val secondTree = Uri.parse("content://second.provider/tree/root%2Fwith%20spaces")

        val firstChild = SafLocation.fromDocumentId(1, firstTree, "dir/with%percent")
        val secondChild = SafLocation.fromDocumentId(2, secondTree, "dir/with%percent")

        assertEquals("first.provider", firstChild.documentUri.authority)
        assertEquals("second.provider", secondChild.documentUri.authority)
        assertEquals(firstChild.documentId, secondChild.documentId)
        assertEquals(
            "dir/with%percent",
            DocumentsContract.getDocumentId(firstChild.documentUri),
        )
    }

    @Test
    fun locationRoundTripsThroughBundle() {
        val treeUri = Uri.parse("content://provider/tree/root%2Fid")
        val location = SafLocation.root(42, treeUri)

        assertEquals(location, SafLocation.fromBundle(location.toBundle()))
        assertEquals("root/id", location.documentId)
    }
}

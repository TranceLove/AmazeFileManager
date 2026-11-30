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

package com.amaze.filemanager.database

import android.os.Build
import android.os.Build.VERSION_CODES.M
import android.os.Build.VERSION_CODES.P
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.amaze.filemanager.database.models.utilities.SafConnection
import com.amaze.filemanager.shadows.ShadowMultiDex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(shadows = [ShadowMultiDex::class], sdk = [M, P, Build.VERSION_CODES.R])
class SafConnectionDaoTest {
    private lateinit var database: UtilitiesDatabase

    @Before
    fun setUp() {
        database =
            Room.inMemoryDatabaseBuilder(
                ApplicationProvider.getApplicationContext(),
                UtilitiesDatabase::class.java,
            ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun lifecycleAndTreeUniqueness() {
        val dao = database.safConnectionDao()
        val connection =
            SafConnection(
                displayName = "First",
                treeUri = "content://provider/tree/one",
                providerAuthority = "provider",
                providerLabel = "Provider",
            )

        val id = dao.insert(connection)
        assertNotEquals(-1L, id)
        assertEquals(-1L, dao.insert(connection))
        assertEquals("First", dao.list().single().displayName)

        dao.update(connection.copy(id = id, displayName = "Renamed", showInSidebar = false))
        assertEquals(false, dao.findById(id)?.showInSidebar)
        assertEquals("Renamed", dao.findById(id)?.displayName)

        dao.deleteById(id)
        assertEquals(emptyList<SafConnection>(), dao.list())
    }
}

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

package com.amaze.filemanager.utils.security

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.M])
class OperationCredentialStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun credentialIsEncryptedOperationScopedAndDeleted() =
        runBlocking {
            val keyProvider = FixedOperationSecretKeyProvider()
            val store = KeystoreOperationCredentialStore(context, keyProvider)
            val operationId = "8f0f2d13-d42f-4ef6-94da-a9078262d252"
            val otherOperationId = "f26d42a2-af3c-49cc-b06b-384af3cad04e"
            val password = "not-a-database-password"

            store.store(operationId, password.toCharArray())

            val credentialFile =
                File(
                    File(context.noBackupFilesDir, "operation-credentials"),
                    "$operationId.credential",
                )
            assertTrue(credentialFile.isFile)
            assertTrue(credentialFile.parentFile == context.noBackupFilesDir.resolve("operation-credentials"))
            assertFalse(String(credentialFile.readBytes(), Charsets.UTF_8).contains(password))
            assertNull(store.read(otherOperationId))
            val copiedCredentialFile =
                File(credentialFile.parentFile, "$otherOperationId.credential")
            credentialFile.copyTo(copiedCredentialFile, overwrite = true)
            assertThrows(OperationCredentialUnavailableException::class.java) {
                runBlocking { store.read(otherOperationId) }
            }
            copiedCredentialFile.delete()

            val storedCredential = requireNotNull(store.read(operationId))
            try {
                assertArrayEquals(password.toCharArray(), storedCredential)
            } finally {
                storedCredential.fill('\u0000')
            }

            store.delete(operationId)
            assertNull(store.read(operationId))
        }

    @Test
    fun unreadableKeystoreKeyFailsInsteadOfReturningAnEmptyCredential() =
        runBlocking {
            val operationId = "e8c950b2-7fe7-4a80-8c28-42b6452710be"
            val writer =
                KeystoreOperationCredentialStore(
                    context,
                    FixedOperationSecretKeyProvider(),
                )
            writer.store(operationId, "password".toCharArray())
            val reader =
                KeystoreOperationCredentialStore(
                    context,
                    MissingOperationSecretKeyProvider(),
                )

            assertThrows(OperationCredentialUnavailableException::class.java) {
                runBlocking { reader.read(operationId) }
            }
            writer.delete(operationId)
        }

    private class FixedOperationSecretKeyProvider : OperationSecretKeyProvider {
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

        override fun getOrCreateKey(): SecretKey = key

        override fun getKey(): SecretKey = key
    }

    private class MissingOperationSecretKeyProvider : OperationSecretKeyProvider {
        override fun getOrCreateKey(): SecretKey = error("No key should be generated in this test.")

        override fun getKey(): SecretKey = throw OperationCredentialUnavailableException("Test key is unavailable.")
    }
}

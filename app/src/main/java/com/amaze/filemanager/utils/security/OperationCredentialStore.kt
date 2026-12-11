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
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface OperationCredentialStore {
    suspend fun store(
        operationId: String,
        credential: CharArray,
    )

    suspend fun read(operationId: String): CharArray?

    suspend fun delete(operationId: String)
}

interface OperationSecretKeyProvider {
    fun getOrCreateKey(): SecretKey

    fun getKey(): SecretKey
}

class OperationCredentialUnavailableException(
    message: String,
    cause: Throwable? = null,
) : GeneralSecurityException(message, cause)

class KeystoreOperationCredentialStore(
    context: Context,
    private val keyProvider: OperationSecretKeyProvider = AndroidOperationSecretKeyProvider(),
) : OperationCredentialStore {
    private val credentialDirectory = File(context.noBackupFilesDir, CREDENTIAL_DIRECTORY)

    override suspend fun store(
        operationId: String,
        credential: CharArray,
    ) {
        withContext(Dispatchers.IO) {
            require(credential.isNotEmpty()) { "Operation credentials must not be empty." }
            val credentialFile = credentialFile(operationId)
            if (!credentialDirectory.exists() && !credentialDirectory.mkdirs()) {
                throw IllegalStateException("Unable to create operation credential storage.")
            }
            if (!credentialDirectory.isDirectory) {
                throw IllegalStateException("Operation credential storage is not a directory.")
            }
            check(!credentialFile.exists()) { "A credential already exists for this operation." }

            var clearText: ByteArray? = null
            var cipherText: ByteArray? = null
            var serialized: ByteArray? = null
            val temporaryFile = File(credentialDirectory, ".$operationId.tmp")
            try {
                clearText = encode(credential)
                val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
                cipher.updateAAD(operationId.toByteArray(StandardCharsets.UTF_8))
                cipherText = cipher.doFinal(clearText)
                val iv = cipher.iv
                check(iv.size == GCM_IV_LENGTH) { "Unexpected credential encryption IV length." }
                serialized = iv + cipherText
                iv.fill(0)

                FileOutputStream(temporaryFile).use { stream ->
                    stream.write(serialized)
                    stream.fd.sync()
                }
                if (!temporaryFile.renameTo(credentialFile)) {
                    throw IllegalStateException("Unable to persist the operation credential.")
                }
            } finally {
                clearText?.fill(0)
                cipherText?.fill(0)
                serialized?.fill(0)
                temporaryFile.delete()
            }
        }
    }

    override suspend fun read(operationId: String): CharArray? =
        withContext(Dispatchers.IO) {
            val credentialFile = credentialFile(operationId)
            if (!credentialFile.exists()) return@withContext null

            val serialized = credentialFile.readBytes()
            try {
                if (serialized.size <= GCM_IV_LENGTH) {
                    throw GeneralSecurityException("Stored operation credential is invalid.")
                }
                val iv = serialized.copyOfRange(0, GCM_IV_LENGTH)
                val cipherText = serialized.copyOfRange(GCM_IV_LENGTH, serialized.size)
                try {
                    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        keyProvider.getKey(),
                        GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv),
                    )
                    cipher.updateAAD(operationId.toByteArray(StandardCharsets.UTF_8))
                    decode(cipher.doFinal(cipherText))
                } finally {
                    iv.fill(0)
                    cipherText.fill(0)
                }
            } catch (exception: GeneralSecurityException) {
                throw OperationCredentialUnavailableException(
                    "The saved credential is unavailable. Re-enter it to retry this operation.",
                    exception,
                )
            } finally {
                serialized.fill(0)
            }
        }

    override suspend fun delete(operationId: String) {
        withContext(Dispatchers.IO) {
            val credentialFile = credentialFile(operationId)
            if (credentialFile.exists() && !credentialFile.delete()) {
                throw IllegalStateException("Unable to remove the operation credential.")
            }
        }
    }

    private fun credentialFile(operationId: String): File {
        try {
            UUID.fromString(operationId)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid operation ID.", exception)
        }
        return File(credentialDirectory, "$operationId.credential")
    }

    private fun encode(credential: CharArray): ByteArray {
        val encoder =
            StandardCharsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val byteBuffer = encoder.encode(CharBuffer.wrap(credential))
        return ByteArray(byteBuffer.remaining()).also(byteBuffer::get)
    }

    private fun decode(credential: ByteArray): CharArray {
        try {
            val decoder =
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            val output =
                CharBuffer.allocate(
                    (credential.size * decoder.maxCharsPerByte()).toInt() + 1,
                )
            decoder.decode(ByteBuffer.wrap(credential), output, true)
            decoder.flush(output)
            output.flip()
            return CharArray(output.remaining()).also(output::get)
        } finally {
            credential.fill(0)
        }
    }

    private class AndroidOperationSecretKeyProvider : OperationSecretKeyProvider {
        override fun getOrCreateKey(): SecretKey {
            val keyStore = loadKeyStore()
            val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existingKey != null) return existingKey

            val keyGenerator =
                KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE,
                )
            keyGenerator.init(
                KeyGenParameterSpec
                    .Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            return keyGenerator.generateKey()
        }

        override fun getKey(): SecretKey {
            val keyStore = loadKeyStore()
            return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                ?: throw OperationCredentialUnavailableException(
                    "The credential encryption key is unavailable.",
                )
        }

        private fun loadKeyStore(): KeyStore =
            KeyStore
                .getInstance(ANDROID_KEYSTORE)
                .apply { load(null) }

        companion object {
            private const val ANDROID_KEYSTORE = "AndroidKeyStore"
            private const val KEY_ALIAS = "amaze.operation.credentials"
        }
    }

    companion object {
        private const val CREDENTIAL_DIRECTORY = "operation-credentials"
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH_BITS = 128
    }
}

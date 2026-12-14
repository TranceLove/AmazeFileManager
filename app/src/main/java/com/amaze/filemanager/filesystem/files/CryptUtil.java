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

package com.amaze.filemanager.filesystem.files;

import static android.os.Build.VERSION.SDK_INT;
import static android.os.Build.VERSION_CODES.JELLY_BEAN_MR2;
import static android.os.Build.VERSION_CODES.KITKAT;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.spec.AlgorithmParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;

import com.amaze.filemanager.BuildConfig;
import com.amaze.filemanager.asynchronous.management.ServiceWatcherUtil;
import com.amaze.filemanager.fileoperations.exceptions.ShellNotRunningException;
import com.amaze.filemanager.fileoperations.filesystem.OpenMode;
import com.amaze.filemanager.filesystem.HybridFile;
import com.amaze.filemanager.filesystem.HybridFileParcelable;
import com.amaze.filemanager.filesystem.MakeDirectoryOperation;
import com.amaze.filemanager.ui.fragments.preferencefragments.PreferencesConstants;
import com.amaze.filemanager.utils.AESCrypt;
import com.amaze.filemanager.utils.ProgressHandler;
import com.amaze.filemanager.utils.security.SecretKeygen;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Created by vishal on 6/4/17.
 *
 * <p>Class provide helper methods to encrypt/decrypt various type of files, or passwords We take
 * the password from user before encrypting file. First, the password is encrypted against the key
 * created in keystore in android {@see #encryptPassword(String)}. We're using AES encryption with
 * GCM as the processor algorithm. The encrypted password is mapped against the file path to be
 * encrypted in database for later use. This is handled by the service invoking this instance. The
 * service then calls the constructor which fires up the subsequent encryption/decryption process.
 *
 * <p>We differentiate between already encrypted files from <i>new ones</i> by encrypting the
 * plaintext {@link PreferencesConstants#ENCRYPT_PASSWORD_MASTER} and {@link
 * PreferencesConstants#ENCRYPT_PASSWORD_FINGERPRINT} against the path in database. At the time of
 * decryption, we check for these values and either retrieve master password from preferences or
 * fire up the fingerprint sensor authentication.
 *
 * <p>From <i>new ones</i> we mean the ones when were encrypted after user changed preference for
 * master password/fingerprint sensor from settings.
 *
 * <p>We use buffered streams to process files, usage of NIO will probably mildly effect the
 * performance.
 *
 * <p>Be sure to use constructors to encrypt/decrypt files only, and to call service through {@link
 * ServiceWatcherUtil} and to initialize watchers beforehand
 */
public class CryptUtil {

  public static final String KEY_STORE_ANDROID = "AndroidKeyStore";
  public static final String KEY_ALIAS_AMAZE = "AmazeKey";
  public static final String ALGO_AES = "AES/GCM/NoPadding";
  // TODO: Generate a random IV every time, and keep track of it (in database against encrypted
  // files)
  private static final String IV =
      BuildConfig.CRYPTO_IV; // 12 byte long IV supported by android for GCM
  private static final int GCM_TAG_LENGTH = 128;
  public static final String CRYPT_EXTENSION = ".aze";
  public static final String AESCRYPT_EXTENSION = ".aes";

  private final CryptOperationCallbacks callbacks;
  private final ArrayList<HybridFile> failedOps;

  /**
   * Constructor will start encryption process serially. Make sure to call with background thread.
   * The result file of encryption will be in the same directory with a {@link #CRYPT_EXTENSION}
   * extension
   *
   * <p>Make sure you're done with encrypting password for this file and map it with this file in
   * database
   *
   * <p>Be sure to use constructors to encrypt/decrypt files only, and to call service through
   * {@link ServiceWatcherUtil} and to initialize watchers beforehand
   *
   * @param sourceFile the file to encrypt
   */
  public CryptUtil(
      @NonNull Context context,
      @NonNull HybridFileParcelable sourceFile,
      @NonNull ProgressHandler progressHandler,
      @NonNull ArrayList<HybridFile> failedOps,
      @NonNull String targetFilename,
      boolean useAesCrypt,
      @Nullable String password)
      throws GeneralSecurityException, IOException {

    this(
        context,
        sourceFile,
        failedOps,
        new HybridFile(
                sourceFile.getMode(),
                sourceFile.getParent(context),
                targetFilename,
                sourceFile.isDirectory())
            .getPath(),
        useAesCrypt,
        password == null ? null : password.toCharArray(),
        legacyCallbacks(progressHandler));
  }

  public CryptUtil(
      @NonNull Context context,
      @NonNull HybridFileParcelable sourceFile,
      @NonNull ArrayList<HybridFile> failedOps,
      @NonNull String targetPath,
      boolean useAesCrypt,
      @Nullable char[] password,
      @NonNull CryptOperationCallbacks callbacks)
      throws GeneralSecurityException, IOException {

    this.callbacks = callbacks;
    this.failedOps = failedOps;

    try {
      int separator = targetPath.lastIndexOf('/');
      if (separator < 0 || separator == targetPath.length() - 1) {
        throw new IllegalArgumentException("The encryption target must include a file name.");
      }
      HybridFile targetDirectory =
          new HybridFile(
              sourceFile.getMode(), separator == 0 ? "/" : targetPath.substring(0, separator));
      encrypt(
          context,
          sourceFile,
          targetDirectory,
          targetPath.substring(separator + 1),
          useAesCrypt,
          password);
    } finally {
      if (password != null) Arrays.fill(password, '\0');
    }
  }

  /**
   * Decrypt the file in specified path. Can be used to open the file (decrypt in cache) or simply
   * decrypt the file in the same (or in a custom preference) directory Make sure to decrypt and
   * check user provided passwords beforehand from database
   *
   * <p>Be sure to use constructors to encrypt/decrypt files only, and to call service through
   * {@link ServiceWatcherUtil} and to initialize watchers beforehand
   *
   * @param baseFile the encrypted file
   * @param targetPath the directory in which file is to be decrypted the source's parent in normal
   *     case
   */
  public CryptUtil(
      @NonNull Context context,
      @NonNull HybridFileParcelable baseFile,
      @NonNull String targetPath,
      @NonNull ProgressHandler progressHandler,
      @NonNull ArrayList<HybridFile> failedOps,
      @Nullable String password)
      throws GeneralSecurityException, IOException {

    this(
        context,
        baseFile,
        targetPath,
        failedOps,
        password == null ? null : password.toCharArray(),
        legacyCallbacks(progressHandler));
  }

  public CryptUtil(
      @NonNull Context context,
      @NonNull HybridFileParcelable baseFile,
      @NonNull String targetPath,
      @NonNull ArrayList<HybridFile> failedOps,
      @Nullable char[] password,
      @NonNull CryptOperationCallbacks callbacks)
      throws GeneralSecurityException, IOException {

    this(context, baseFile, targetPath, baseFile.getMode(), failedOps, password, callbacks);
  }

  public CryptUtil(
      @NonNull Context context,
      @NonNull HybridFileParcelable baseFile,
      @NonNull String targetPath,
      @NonNull OpenMode targetMode,
      @NonNull ArrayList<HybridFile> failedOps,
      @Nullable char[] password,
      @NonNull CryptOperationCallbacks callbacks)
      throws GeneralSecurityException, IOException {

    this.callbacks = callbacks;
    this.failedOps = failedOps;
    boolean useAesCrypt = baseFile.getName().endsWith(AESCRYPT_EXTENSION);

    String cachePath =
        context.getExternalCacheDir() == null
            ? null
            : context.getExternalCacheDir().getAbsolutePath();
    HybridFile targetDirectory =
        new HybridFile(targetPath.equals(cachePath) ? OpenMode.FILE : targetMode, targetPath);
    try {
      decrypt(context, baseFile, targetDirectory, useAesCrypt, password);
    } finally {
      if (password != null) Arrays.fill(password, '\0');
    }
  }

  /**
   * Wrapper around handling decryption for directory tree
   *
   * @param sourceFile the source file to decrypt
   * @param targetDirectory the target directory inside which we're going to decrypt
   */
  private void decrypt(
      @NonNull final Context context,
      @NonNull HybridFileParcelable sourceFile,
      @NonNull HybridFile targetDirectory,
      boolean useAescrypt,
      @Nullable char[] password)
      throws GeneralSecurityException, IOException {

    if (callbacks.isCancellationRequested()) {
      throw new java.util.concurrent.CancellationException("Crypto operation was cancelled.");
    }
    if (sourceFile.isDirectory()) {

      final HybridFile hFile =
          new HybridFile(
              targetDirectory.getMode(),
              targetDirectory.getPath(),
              sourceFile
                  .getName(context)
                  .replace(CRYPT_EXTENSION, "")
                  .replace(AESCRYPT_EXTENSION, ""),
              sourceFile.isDirectory());
      MakeDirectoryOperation.mkdirs(context, hFile);

      sourceFile.forEachChildrenFile(
          context,
          sourceFile.isRoot(),
          file -> {
            try {
              decrypt(context, file, hFile, useAescrypt, password);
            } catch (IOException | GeneralSecurityException e) {
              throw new IllegalStateException(e); // throw unchecked exception, no throws needed
            }
          });
    } else {

      if (!sourceFile.getPath().endsWith(CRYPT_EXTENSION)
          && !sourceFile.getPath().endsWith(AESCRYPT_EXTENSION)) {
        failedOps.add(sourceFile);
        return;
      }

      HybridFile targetFile =
          new HybridFile(
              targetDirectory.getMode(),
              targetDirectory.getPath(),
              sourceFile
                  .getName(context)
                  .replace(CRYPT_EXTENSION, "")
                  .replace(AESCRYPT_EXTENSION, ""),
              sourceFile.isDirectory());

      callbacks.onFileStarted(sourceFile.getName(context));

      boolean outputOpened = false;
      try (BufferedInputStream inputStream =
          new BufferedInputStream(
              sourceFile.getInputStream(context), GenericCopyUtil.DEFAULT_BUFFER_SIZE)) {
        BufferedOutputStream outputStream =
            new BufferedOutputStream(
                targetFile.getOutputStream(context), GenericCopyUtil.DEFAULT_BUFFER_SIZE);
        outputOpened = true;
        try (outputStream) {
          if (useAescrypt) {
            if (password == null) {
              throw new GeneralSecurityException("An AES-Crypt password is required.");
            }
            AESCrypt crypt = new AESCrypt(password);
            try {
              crypt.decrypt(sourceFile.getSize(), inputStream, outputStream, callbacks);
            } finally {
              crypt.clearPassword();
            }
          } else {
            doEncrypt(inputStream, outputStream, Cipher.DECRYPT_MODE);
          }
        }
      } catch (IOException
          | GeneralSecurityException
          | java.util.concurrent.CancellationException e) {
        if (outputOpened) deletePartialTarget(context, targetFile, e);
        throw e;
      }
    }
  }

  /**
   * Wrapper around handling encryption in directory tree
   *
   * @param sourceFile the source file to encrypt
   * @param targetDirectory the target directory in which we're going to encrypt
   */
  private void encrypt(
      @NonNull final Context context,
      @NonNull HybridFileParcelable sourceFile,
      @NonNull HybridFile targetDirectory,
      @NonNull String targetFilename,
      boolean useAesCrypt,
      @Nullable char[] password)
      throws GeneralSecurityException, IOException {

    if (callbacks.isCancellationRequested()) {
      throw new java.util.concurrent.CancellationException("Crypto operation was cancelled.");
    }
    if (sourceFile.isDirectory()) {

      // succeed #CRYPT_EXTENSION at end of directory/file name
      final HybridFile hFile =
          new HybridFile(
              targetDirectory.getMode(),
              targetDirectory.getPath(),
              targetFilename,
              sourceFile.isDirectory());
      MakeDirectoryOperation.mkdirs(context, hFile);

      sourceFile.forEachChildrenFile(
          context,
          sourceFile.isRoot(),
          file -> {
            try {
              encrypt(
                  context,
                  file,
                  hFile,
                  file.getName(context).concat(useAesCrypt ? AESCRYPT_EXTENSION : CRYPT_EXTENSION),
                  useAesCrypt,
                  password);
            } catch (IOException | GeneralSecurityException e) {
              throw new IllegalStateException(e); // throw unchecked exception, no throws needed
            }
          });
    } else {

      if (sourceFile.getName(context).endsWith(CRYPT_EXTENSION)
          || sourceFile.getName(context).endsWith(AESCRYPT_EXTENSION)) {
        failedOps.add(sourceFile);
        return;
      }

      // succeed #CRYPT_EXTENSION at end of directory/file name
      HybridFile targetFile =
          new HybridFile(
              targetDirectory.getMode(),
              targetDirectory.getPath(),
              targetFilename,
              sourceFile.isDirectory());

      callbacks.onFileStarted(sourceFile.getName(context));

      boolean outputOpened = false;
      try (BufferedInputStream inputStream =
          new BufferedInputStream(
              sourceFile.getInputStream(context), GenericCopyUtil.DEFAULT_BUFFER_SIZE)) {
        BufferedOutputStream outputStream =
            new BufferedOutputStream(
                targetFile.getOutputStream(context), GenericCopyUtil.DEFAULT_BUFFER_SIZE);
        outputOpened = true;
        try (outputStream) {
          if (useAesCrypt) {
            if (password == null) {
              throw new GeneralSecurityException("An AES-Crypt password is required.");
            }
            AESCrypt crypt = new AESCrypt(password);
            try {
              crypt.encrypt(AESCrypt.AESCRYPT_SPEC_VERSION, inputStream, outputStream, callbacks);
            } finally {
              crypt.clearPassword();
            }
          } else {
            doEncrypt(inputStream, outputStream, Cipher.ENCRYPT_MODE);
          }
        }
      } catch (IOException
          | GeneralSecurityException
          | java.util.concurrent.CancellationException e) {
        if (outputOpened) deletePartialTarget(context, targetFile, e);
        throw e;
      }
    }
  }

  private static void deletePartialTarget(
      Context context, HybridFile targetFile, Exception failure) {
    try {
      if (targetFile.exists() && !targetFile.delete(context, false) && targetFile.exists()) {
        failure.addSuppressed(new IOException("Unable to remove the partial crypto output."));
      }
    } catch (IOException | ShellNotRunningException e) {
      failure.addSuppressed(e);
    }
  }

  /**
   * Core encryption/decryption routine.
   *
   * @param inputStream stream associated with the file to be encrypted
   * @param outputStream stream associated with new output encrypted file
   * @param operationMode either <code>Cipher.ENCRYPT_MODE</code> or <code>Cipher.DECRYPT_MODE
   *     </code>
   */
  private void doEncrypt(
      BufferedInputStream inputStream, BufferedOutputStream outputStream, int operationMode)
      throws GeneralSecurityException, IOException {

    Cipher cipher = Cipher.getInstance(ALGO_AES);
    AlgorithmParameterSpec parameterSpec;
    if (SDK_INT >= KITKAT) {
      parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, IV.getBytes());
    } else {
      parameterSpec = new IvParameterSpec(IV.getBytes());
    }

    Key secretKey = SecretKeygen.INSTANCE.getSecretKey();
    if (secretKey == null) {
      throw new GeneralSecurityException("Unable to initialize the Amaze encryption key.");
    } else {
      cipher.init(operationMode, secretKey, parameterSpec);

      byte[] buffer = new byte[GenericCopyUtil.DEFAULT_BUFFER_SIZE];
      int count;

      try (CipherOutputStream cipherOutputStream = new CipherOutputStream(outputStream, cipher)) {
        while ((count = inputStream.read(buffer)) != -1) {
          if (callbacks.isCancellationRequested()) {
            throw new java.util.concurrent.CancellationException("Crypto operation was cancelled.");
          }
          cipherOutputStream.write(buffer, 0, count);
          callbacks.onBytesProcessed(count);
        }
      }
    }
  }

  private static CryptOperationCallbacks legacyCallbacks(ProgressHandler progressHandler) {
    return new CryptOperationCallbacks() {
      @Override
      public boolean isCancellationRequested() {
        return progressHandler.getCancelled();
      }

      @Override
      public void onFileStarted(String name) {
        progressHandler.setFileName(name);
      }

      @Override
      public void onBytesProcessed(long bytes) {
        ServiceWatcherUtil.position += bytes;
      }
    };
  }

  /**
   * Method initializes a Cipher to be used by {@link
   * android.hardware.fingerprint.FingerprintManager}
   */
  public static Cipher initCipher() throws GeneralSecurityException {
    Cipher cipher = null;
    if (SDK_INT >= KITKAT) {
      cipher = Cipher.getInstance(ALGO_AES);
      GCMParameterSpec gcmParameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH, IV.getBytes());
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeygen.INSTANCE.getSecretKey(), gcmParameterSpec);
    } else if (SDK_INT >= JELLY_BEAN_MR2) {
      cipher = Cipher.getInstance(ALGO_AES);
      cipher.init(Cipher.ENCRYPT_MODE, SecretKeygen.INSTANCE.getSecretKey());
    }
    return cipher;
  }
}

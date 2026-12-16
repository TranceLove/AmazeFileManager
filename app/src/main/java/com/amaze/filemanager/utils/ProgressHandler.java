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

package com.amaze.filemanager.utils;

/**
 * Created by arpitkh96 on 18/8/16.
 *
 * <p>Tracks file-operation progress and notifies the operation-specific progress listener.
 */
public class ProgressHandler {

  /**
   * total number of bytes to be processed Volatile because non volatile long r/w are not atomic
   * (see Java Language Specification 17.7)
   */
  private volatile long totalSize = 0L;

  /**
   * total bytes written in process so far Volatile because non volatile long r/w are not atomic
   * (see Java Language Specification 17.7)
   */
  private volatile long writtenSize = 0L;

  /** total number of source files to be processed */
  private volatile int sourceFiles = 0;

  /** number of source files processed so far */
  private volatile int sourceFilesProcessed = 0;

  /** file name currently being processed */
  private volatile String fileName;

  /** Whether the current file operation should stop. */
  private volatile boolean isCancelled = false;

  /** callback interface to interact with process viewer fragment and notification */
  private volatile ProgressListener progressListener;

  /** Constructor to start an instance when we don't know of total files or size */
  public ProgressHandler() {}

  /**
   * publish progress after calculating the write length
   *
   * @param newPosition the position of byte for file being processed
   */
  public synchronized void addWrittenLength(long newPosition) {
    long speedRaw = (newPosition - writtenSize);
    this.writtenSize = newPosition;

    progressListener.onProgressed(speedRaw);
  }

  public void setFileName(String fileName) {
    this.fileName = fileName;
  }

  public String getFileName() {
    return fileName;
  }

  public void setSourceFilesProcessed(int sourceFilesProcessed) {
    this.sourceFilesProcessed = sourceFilesProcessed;
  }

  public int getSourceFilesProcessed() {
    return sourceFilesProcessed;
  }

  public void setSourceSize(int sourceFiles) {
    this.sourceFiles = sourceFiles;
  }

  public int getSourceSize() {
    return sourceFiles;
  }

  // dynamically setting total size, useful in case files are compressed
  public void setTotalSize(long totalSize) {
    this.totalSize = totalSize;
  }

  public long getTotalSize() {
    return this.totalSize;
  }

  public void setCancelled(boolean isCancelled) {
    this.isCancelled = isCancelled;
  }

  public boolean getCancelled() {
    return isCancelled;
  }

  public long getWrittenSize() {
    return writtenSize;
  }

  public void setProgressListener(ProgressListener progressListener) {
    this.progressListener = progressListener;
  }

  public synchronized float getPercentProgress() {
    if (totalSize == 0)
      return 0f; // Sometimes the total size is 0, because of metadata not being measured
    return ((float) writtenSize / totalSize) * 100;
  }

  /** Receives the calculated byte rate for the current operation. */
  public interface ProgressListener {
    /**
     * @param speed raw write speed in bytes
     */
    void onProgressed(long speed);
  }
}

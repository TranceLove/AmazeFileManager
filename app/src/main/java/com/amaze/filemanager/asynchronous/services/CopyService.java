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

package com.amaze.filemanager.asynchronous.services;

import static android.app.PendingIntent.FLAG_UPDATE_CURRENT;

import java.util.ArrayList;
import java.util.concurrent.CancellationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.amaze.filemanager.R;
import com.amaze.filemanager.application.AppConfig;
import com.amaze.filemanager.asynchronous.asynctasks.DeleteTask;
import com.amaze.filemanager.asynchronous.management.ServiceWatcherUtil;
import com.amaze.filemanager.asynchronous.work.CopyOperationResult;
import com.amaze.filemanager.asynchronous.work.CopyOperationRunner;
import com.amaze.filemanager.database.CryptHandler;
import com.amaze.filemanager.database.models.explorer.EncryptedEntry;
import com.amaze.filemanager.database.models.operations.ConflictSetting;
import com.amaze.filemanager.database.models.operations.CopyRequest;
import com.amaze.filemanager.database.models.operations.OperationSource;
import com.amaze.filemanager.fileoperations.filesystem.OpenMode;
import com.amaze.filemanager.filesystem.HybridFile;
import com.amaze.filemanager.filesystem.HybridFileParcelable;
import com.amaze.filemanager.filesystem.files.CryptUtil;
import com.amaze.filemanager.filesystem.files.FileUtils;
import com.amaze.filemanager.ui.activities.MainActivity;
import com.amaze.filemanager.ui.notifications.NotificationConstants;
import com.amaze.filemanager.utils.ContextCompatExtKt;
import com.amaze.filemanager.utils.DatapointParcelable;
import com.amaze.filemanager.utils.ObtainableServiceBinder;
import com.amaze.filemanager.utils.ProgressHandler;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.IBinder;
import android.widget.RemoteViews;
import android.widget.Toast;

import androidx.annotation.StringRes;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

public class CopyService extends AbstractProgressiveService {
  private static final Logger LOG = LoggerFactory.getLogger(CopyService.class);
  public static final String TAG_IS_ROOT_EXPLORER = "is_root";
  public static final String TAG_COPY_TARGET = "COPY_DIRECTORY";
  public static final String TAG_COPY_SOURCES = "FILE_PATHS";
  public static final String TAG_COPY_OPEN_MODE = "MODE"; // target open mode
  public static final String TAG_COPY_MOVE = "move";
  private static final String TAG_COPY_START_ID = "id";

  public static final String TAG_BROADCAST_COPY_CANCEL = "copycancel";

  private NotificationManagerCompat mNotifyManager;
  private NotificationCompat.Builder mBuilder;
  private Context c;

  private final IBinder mBinder = new ObtainableServiceBinder<>(this);
  private ServiceWatcherUtil watcherUtil;
  private final ProgressHandler progressHandler = new ProgressHandler();
  private ProgressListener progressListener;
  // list of data packages, to initiate chart in process viewer fragment
  private final ArrayList<DatapointParcelable> dataPackages = new ArrayList<>();
  private RemoteViews customSmallContentViews, customBigContentViews;

  @Override
  public void onCreate() {
    super.onCreate();
    c = getApplicationContext();
    ContextCompatExtKt.registerReceiverCompat(
        this,
        cancelReceiver,
        new IntentFilter(TAG_BROADCAST_COPY_CANCEL),
        ContextCompat.RECEIVER_NOT_EXPORTED);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, final int startId) {
    Bundle b = new Bundle();
    boolean isRootExplorer = intent.getBooleanExtra(TAG_IS_ROOT_EXPLORER, false);
    ArrayList<HybridFileParcelable> files = intent.getParcelableArrayListExtra(TAG_COPY_SOURCES);
    String targetPath = intent.getStringExtra(TAG_COPY_TARGET);
    int mode = intent.getIntExtra(TAG_COPY_OPEN_MODE, OpenMode.UNKNOWN.ordinal());
    final boolean move = intent.getBooleanExtra(TAG_COPY_MOVE, false);
    SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(c);
    int accentColor =
        ((AppConfig) getApplication())
            .getUtilsProvider()
            .getColorPreference()
            .getCurrentUserColorPreferences(this, sharedPreferences)
            .getAccent();

    mNotifyManager = NotificationManagerCompat.from(getApplicationContext());
    b.putInt(TAG_COPY_START_ID, startId);

    Intent notificationIntent = new Intent(this, MainActivity.class);
    notificationIntent.setAction(Intent.ACTION_MAIN);
    notificationIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    notificationIntent.putExtra(MainActivity.KEY_INTENT_PROCESS_VIEWER, true);
    PendingIntent pendingIntent =
        PendingIntent.getActivity(this, 0, notificationIntent, getPendingIntentFlag(0));

    customSmallContentViews =
        new RemoteViews(getPackageName(), R.layout.notification_service_small);
    customBigContentViews = new RemoteViews(getPackageName(), R.layout.notification_service_big);

    Intent stopIntent = new Intent(TAG_BROADCAST_COPY_CANCEL);
    PendingIntent stopPendingIntent =
        PendingIntent.getBroadcast(c, 1234, stopIntent, getPendingIntentFlag(FLAG_UPDATE_CURRENT));
    NotificationCompat.Action action =
        new NotificationCompat.Action(
            R.drawable.ic_content_copy_white_36dp, getString(R.string.stop_ftp), stopPendingIntent);

    mBuilder =
        new NotificationCompat.Builder(c, NotificationConstants.CHANNEL_NORMAL_ID)
            .setContentIntent(pendingIntent)
            .setSmallIcon(R.drawable.ic_content_copy_white_36dp)
            .setCustomContentView(customSmallContentViews)
            .setCustomBigContentView(customBigContentViews)
            .setCustomHeadsUpContentView(customSmallContentViews)
            .setStyle(new NotificationCompat.DecoratedCustomViewStyle())
            .addAction(action)
            .setOngoing(true)
            .setColor(accentColor);

    // set default notification views text

    NotificationConstants.setMetadata(c, mBuilder, NotificationConstants.TYPE_NORMAL);

    startForeground(NotificationConstants.COPY_ID, mBuilder.build());
    initNotificationViews();

    b.putBoolean(TAG_COPY_MOVE, move);
    b.putString(TAG_COPY_TARGET, targetPath);
    b.putInt(TAG_COPY_OPEN_MODE, mode);
    b.putParcelableArrayList(TAG_COPY_SOURCES, files);

    super.onStartCommand(intent, flags, startId);
    super.progressHalted();
    // going async
    new DoInBackground(isRootExplorer).execute(b);

    // If we get killed, after returning from here, restart
    return START_NOT_STICKY;
  }

  @Override
  protected NotificationManagerCompat getNotificationManager() {
    return mNotifyManager;
  }

  @Override
  protected NotificationCompat.Builder getNotificationBuilder() {
    return mBuilder;
  }

  @Override
  protected int getNotificationId() {
    return NotificationConstants.COPY_ID;
  }

  @Override
  protected RemoteViews getNotificationCustomViewSmall() {
    return customSmallContentViews;
  }

  @Override
  protected RemoteViews getNotificationCustomViewBig() {
    return customBigContentViews;
  }

  @Override
  @StringRes
  protected int getTitle(boolean move) {
    return move ? R.string.moving : R.string.copying;
  }

  public ProgressListener getProgressListener() {
    return progressListener;
  }

  @Override
  public void setProgressListener(ProgressListener progressListener) {
    this.progressListener = progressListener;
  }

  @Override
  protected ArrayList<DatapointParcelable> getDataPackages() {
    return dataPackages;
  }

  @Override
  protected ProgressHandler getProgressHandler() {
    return progressHandler;
  }

  @Override
  protected void clearDataPackages() {
    dataPackages.clear();
  }

  public void onDestroy() {
    super.onDestroy();
    unregisterReceiver(cancelReceiver);
  }

  private class DoInBackground extends AsyncTask<Bundle, Void, Void> {
    boolean move;
    private Copy copy;
    private String targetPath;
    private final boolean isRootExplorer;

    private DoInBackground(boolean isRootExplorer) {
      this.isRootExplorer = isRootExplorer;
    }

    protected Void doInBackground(Bundle... p1) {

      ArrayList<HybridFileParcelable> sourceFiles = p1[0].getParcelableArrayList(TAG_COPY_SOURCES);

      // setting up service watchers and initial data packages
      // finding total size on background thread (this is necessary condition for SMB!)
      long totalSize = FileUtils.getTotalBytes(sourceFiles, c);
      int totalSourceFiles = sourceFiles.size();
      targetPath = p1[0].getString(TAG_COPY_TARGET);
      move = p1[0].getBoolean(TAG_COPY_MOVE);

      progressHandler.setSourceSize(totalSourceFiles);
      progressHandler.setTotalSize(totalSize);

      progressHandler.setProgressListener((speed) -> publishResults(speed, false, move));

      watcherUtil = new ServiceWatcherUtil(progressHandler);

      addFirstDatapoint(sourceFiles.get(0).getName(c), sourceFiles.size(), totalSize, move);

      OpenMode openMode = OpenMode.getOpenMode(p1[0].getInt(TAG_COPY_OPEN_MODE));
      copy = new Copy();
      copy.execute(sourceFiles, targetPath, move, openMode, isRootExplorer);

      if (copy.failedFOps.size() == 0) {

        // adding/updating new encrypted db entry if any encrypted file was copied/moved
        for (HybridFileParcelable sourceFile : sourceFiles) {
          try {
            findAndReplaceEncryptedEntry(sourceFile);
          } catch (Exception e) {
            // unable to modify encrypted entry in database
            Toast.makeText(c, getString(R.string.encryption_fail_copy), Toast.LENGTH_SHORT).show();
          }
        }
      }
      return null;
    }

    @Override
    public void onPostExecute(Void b) {

      super.onPostExecute(b);
      //  publishResults(b, "", totalSourceFiles, totalSourceFiles, totalSize, totalSize, 0, true,
      // move);
      // stopping watcher if not yet finished
      watcherUtil.stopWatch();
      finalizeNotification(copy.failedFOps, move);

      Intent intent = new Intent(MainActivity.KEY_INTENT_LOAD_LIST);
      intent.putExtra(MainActivity.KEY_INTENT_LOAD_LIST_FILE, targetPath);
      intent.setPackage(getPackageName());
      sendBroadcast(intent);
      stopSelf();
    }

    /**
     * Iterates through every file to find an encrypted file and update/add a new entry about it's
     * metadata in the database
     *
     * @param sourceFile the file which is to be iterated
     */
    private void findAndReplaceEncryptedEntry(HybridFileParcelable sourceFile) {

      // even directories can end with CRYPT_EXTENSION
      if (sourceFile.isDirectory() && !sourceFile.getName(c).endsWith(CryptUtil.CRYPT_EXTENSION)) {
        sourceFile.forEachChildrenFile(
            getApplicationContext(),
            isRootExplorer,
            file -> {
              // iterating each file inside source files which were copied to find instance of
              // any copied / moved encrypted file
              findAndReplaceEncryptedEntry(file);
            });
      } else {

        if (sourceFile.getName(c).endsWith(CryptUtil.CRYPT_EXTENSION)) {
          try {

            CryptHandler cryptHandler = CryptHandler.INSTANCE;
            EncryptedEntry oldEntry = cryptHandler.findEntry(sourceFile.getPath());
            EncryptedEntry newEntry = new EncryptedEntry();

            newEntry.setPassword(oldEntry.getPassword());
            newEntry.setPath(targetPath + "/" + sourceFile.getName(c));

            if (move) {

              // file was been moved, update the existing entry
              newEntry.setId(oldEntry.getId());
              cryptHandler.updateEntry(oldEntry, newEntry);
            } else {
              // file was copied, create a new entry with same data
              cryptHandler.addEntry(newEntry);
            }
          } catch (Exception e) {
            LOG.warn("failed to find and replace encrypted entry after copy", e);
            // couldn't change the entry, leave it alone
          }
        }
      }
    }

    class Copy {

      ArrayList<HybridFile> failedFOps;

      Copy() {
        failedFOps = new ArrayList<>();
      }

      public void execute(
          final ArrayList<HybridFileParcelable> sourceFiles,
          final String targetPath,
          final boolean move,
          OpenMode mode,
          boolean rootExplorer) {
        watcherUtil.watch(CopyService.this);
        ArrayList<OperationSource> sources = new ArrayList<>();
        ArrayList<String> sourcePaths = new ArrayList<>();
        for (HybridFileParcelable source : sourceFiles) {
          sources.add(
              new OperationSource(
                  source.getPath(),
                  source.getMode(),
                  source.getName(c),
                  source.getSize(),
                  source.lastModified(),
                  source.isDirectory()));
          sourcePaths.add(source.getPath());
        }
        OpenMode targetMode =
            targetPath.contains(getExternalCacheDir().getPath()) ? OpenMode.FILE : mode;
        CopyRequest request =
            new CopyRequest(
                sourcePaths,
                targetPath,
                move,
                targetMode,
                rootExplorer,
                ConflictSetting.OVERWRITE,
                sources);
        try {
          CopyOperationResult result =
              CopyOperationRunner.runLegacy(
                  c,
                  request,
                  progress -> {
                    if (progress.getCurrentItem() != null) {
                      progressHandler.setFileName(progress.getCurrentItem());
                    }
                    progressHandler.setSourceFilesProcessed((int) progress.getItemsCompleted());
                    ServiceWatcherUtil.position = progress.getBytesCompleted();
                  },
                  progressHandler::getCancelled,
                  () -> AppConfig.toast(c, c.getString(R.string.copy_low_memory)));
          for (String failedPath : result.getFailedSourcePaths()) {
            for (HybridFileParcelable source : sourceFiles) {
              if (source.getPath().equals(failedPath)) failedFOps.add(source);
            }
          }
          if (move && result.getFailedSourcePaths().isEmpty() && !progressHandler.getCancelled()) {
            new DeleteTask(c, true).execute(sourceFiles);
          }
        } catch (CancellationException exception) {
          LOG.debug("Copy operation was cancelled");
          failedFOps.addAll(sourceFiles);
        }
      }
    }
  }

  private final BroadcastReceiver cancelReceiver =
      new BroadcastReceiver() {

        @Override
        public void onReceive(Context context, Intent intent) {
          // cancel operation
          progressHandler.setCancelled(true);
        }
      };

  @Override
  public IBinder onBind(Intent arg0) {
    return mBinder;
  }
}

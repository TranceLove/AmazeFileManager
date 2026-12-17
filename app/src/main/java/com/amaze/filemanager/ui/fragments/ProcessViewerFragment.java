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

package com.amaze.filemanager.ui.fragments;

import static androidx.core.text.HtmlCompat.FROM_HTML_MODE_COMPACT;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.amaze.filemanager.R;
import com.amaze.filemanager.application.AppConfig;
import com.amaze.filemanager.asynchronous.work.OperationCancellationReceiver;
import com.amaze.filemanager.asynchronous.work.OperationNotificationController;
import com.amaze.filemanager.database.OperationRepository;
import com.amaze.filemanager.database.models.operations.OperationEntity;
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity;
import com.amaze.filemanager.database.models.operations.OperationState;
import com.amaze.filemanager.database.models.operations.OperationType;
import com.amaze.filemanager.databinding.ProcessparentBinding;
import com.amaze.filemanager.filesystem.files.FileUtils;
import com.amaze.filemanager.ui.activities.MainActivity;
import com.amaze.filemanager.ui.theme.AppTheme;
import com.amaze.filemanager.utils.Utils;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.github.mikephil.charting.interfaces.datasets.ILineDataSet;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.text.HtmlCompat;
import androidx.fragment.app.Fragment;

import io.reactivex.android.schedulers.AndroidSchedulers;
import io.reactivex.disposables.Disposable;
import io.reactivex.schedulers.Schedulers;

public class ProcessViewerFragment extends Fragment {
  private static final Logger LOG = LoggerFactory.getLogger(ProcessViewerFragment.class);
  private static final String STATE_SELECTED_OPERATION_ID = "selected_operation_id";

  private boolean isInitialized = false;
  private MainActivity mainActivity;
  private int accentColor;
  private final LineData lineData = new LineData();
  private ProcessparentBinding binding = null;
  private String requestedOperationId;
  private String displayedOperationId;
  private OperationEntity displayedOperation;
  private List<OperationProgressSampleEntity> displayedSamples = new ArrayList<>();
  private OperationProgressSampleEntity previousSample;
  private long lastSampledAt = Long.MIN_VALUE;
  private Disposable operationSubscription;
  private Disposable progressSubscription;
  private List<OperationEntity> visibleOperations = new ArrayList<>();
  private boolean updatingOperationSelector;

  @Override
  public View onCreateView(
      @NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
    binding = ProcessparentBinding.inflate(inflater);
    View rootView = binding.getRoot();

    mainActivity = (MainActivity) getActivity();
    requestedOperationId =
        savedInstanceState != null
            ? savedInstanceState.getString(STATE_SELECTED_OPERATION_ID)
            : getArguments() == null
                ? null
                : getArguments().getString(OperationNotificationController.EXTRA_OPERATION_ID);
    isInitialized = false;
    lineData.clearValues();
    displayedSamples = new ArrayList<>();
    previousSample = null;
    lastSampledAt = Long.MIN_VALUE;

    accentColor = mainActivity.getAccent();
    if (mainActivity.getAppTheme().equals(AppTheme.DARK)
        || mainActivity.getAppTheme().equals(AppTheme.BLACK))
      rootView.setBackgroundResource((R.color.cardView_background));

    if (mainActivity.getAppTheme().equals(AppTheme.DARK)
        || mainActivity.getAppTheme().equals(AppTheme.BLACK)) {

      binding.deleteButton.setImageResource(R.drawable.ic_action_cancel);
      binding.cardView.setCardBackgroundColor(
          Utils.getColor(getContext(), R.color.cardView_foreground));
      binding.cardView.setCardElevation(0f);
    }

    return rootView;
  }

  @Override
  public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
    super.onViewCreated(view, savedInstanceState);

    mainActivity.getAppbar().setTitle(R.string.process_viewer);
    mainActivity.hideFab();
    mainActivity.getAppbar().getBottomBar().setVisibility(View.GONE);
    mainActivity.supportInvalidateOptionsMenu();

    int skin_color = mainActivity.getCurrentColorPreference().getPrimaryFirstTab();
    int skinTwoColor = mainActivity.getCurrentColorPreference().getPrimarySecondTab();
    accentColor = mainActivity.getAccent();

    mainActivity.updateViews(
        new ColorDrawable(MainActivity.currentTab == 1 ? skinTwoColor : skin_color));
  }

  @Override
  public void onResume() {
    super.onResume();

    observeWorkManagerOperations();
  }

  @Override
  public void onPause() {
    super.onPause();
    disposeOperationSubscriptions();
  }

  @Override
  public void onSaveInstanceState(@NonNull Bundle outState) {
    super.onSaveInstanceState(outState);
    outState.putString(
        STATE_SELECTED_OPERATION_ID,
        displayedOperationId == null ? requestedOperationId : displayedOperationId);
  }

  @Override
  public void onDestroyView() {
    super.onDestroyView();
    binding = null;
    mainActivity = null;
  }

  private void observeWorkManagerOperations() {
    OperationRepository repository =
        new OperationRepository(
            ((AppConfig) requireActivity().getApplication()).getOperationDatabase(),
            () -> System.currentTimeMillis(),
            () -> java.util.UUID.randomUUID().toString());
    operationSubscription =
        repository
            .observeProcessOperations(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7))
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe(
                operations -> showPersistedOperation(repository, operations),
                error -> LOG.error("Unable to observe persisted operations", error));
  }

  private void showPersistedOperation(
      OperationRepository repository, List<OperationEntity> operations) {
    if (binding == null) return;
    updateOperationSelector(repository, operations);

    OperationEntity operation = findPersistedOperation(operations);
    if (operation == null) {
      if (displayedOperationId != null
          && operations.stream()
              .noneMatch(item -> displayedOperationId.equals(item.getOperationId()))) {
        displayedOperationId = null;
        displayedOperation = null;
        disposeProgressSubscription();
        resetDisplayedProgress();
      }
      return;
    }

    String operationId = operation.getOperationId();
    boolean selectionChanged = !operationId.equals(displayedOperationId);
    displayedOperationId = operationId;
    displayedOperation = operation;

    if (selectionChanged) {
      disposeProgressSubscription();
      resetDisplayedProgress();
    }

    if (selectionChanged || progressSubscription == null || progressSubscription.isDisposed()) {
      progressSubscription =
          repository
              .observeProgressSamples(operationId)
              .subscribeOn(Schedulers.io())
              .observeOn(AndroidSchedulers.mainThread())
              .subscribe(
                  samples -> {
                    displayedSamples = samples;
                    renderPersistedOperation();
                  },
                  error -> LOG.error("Unable to observe progress for operation", error));
    }

    renderPersistedOperation();
  }

  private void updateOperationSelector(
      OperationRepository repository, List<OperationEntity> operations) {
    visibleOperations =
        operations.stream()
            .filter(operation -> isWorkManagerOperation(operation.getType()))
            .sorted(
                (first, second) -> {
                  boolean firstActive = !first.getState().isTerminal();
                  boolean secondActive = !second.getState().isTerminal();
                  if (firstActive != secondActive) return firstActive ? -1 : 1;
                  return Long.compare(second.getCreatedAt(), first.getCreatedAt());
                })
            .collect(java.util.stream.Collectors.toList());

    List<String> labels = new ArrayList<>();
    for (OperationEntity operation : visibleOperations) {
      String label = operation.getDisplayName();
      if (!operation.getState().isTerminal()) {
        label += " - " + getResources().getString(operationTitle(operation.getType()));
      }
      labels.add(label);
    }

    updatingOperationSelector = true;
    ArrayAdapter<String> adapter =
        new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, labels);
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    binding.operationSelector.setAdapter(adapter);
    for (int index = 0; index < visibleOperations.size(); index++) {
      OperationEntity operation = visibleOperations.get(index);
      if (operation.getOperationId().equals(displayedOperationId)
          || operation.getOperationId().equals(requestedOperationId)) {
        binding.operationSelector.setSelection(index);
        break;
      }
    }
    updatingOperationSelector = false;

    binding.operationSelector.setOnItemSelectedListener(
        new AdapterView.OnItemSelectedListener() {
          @Override
          public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            if (updatingOperationSelector || position >= visibleOperations.size()) return;
            OperationEntity selected = visibleOperations.get(position);
            if (selected.getOperationId().equals(displayedOperationId)) {
              return;
            }
            requestedOperationId = selected.getOperationId();
            displayedOperationId = null;
            showPersistedOperation(repository, visibleOperations);
          }

          @Override
          public void onNothingSelected(AdapterView<?> parent) {}
        });
  }

  @Nullable
  private OperationEntity findPersistedOperation(List<OperationEntity> operations) {
    if (requestedOperationId != null) {
      return operations.stream()
          .filter(operation -> requestedOperationId.equals(operation.getOperationId()))
          .filter(operation -> isWorkManagerOperation(operation.getType()))
          .findFirst()
          .orElse(null);
    }

    if (displayedOperationId != null) {
      OperationEntity displayed =
          operations.stream()
              .filter(operation -> displayedOperationId.equals(operation.getOperationId()))
              .findFirst()
              .orElse(null);
      if (displayed != null) return displayed;
    }

    return operations.stream()
        .filter(operation -> isWorkManagerOperation(operation.getType()))
        .filter(operation -> !operation.getState().isTerminal())
        .findFirst()
        .orElse(null);
  }

  private boolean isWorkManagerOperation(OperationType type) {
    return type == OperationType.ZIP
        || type == OperationType.COPY
        || type == OperationType.MOVE
        || type == OperationType.ENCRYPT
        || type == OperationType.DECRYPT
        || type == OperationType.EXTRACT;
  }

  private void renderPersistedOperation() {
    OperationEntity operation = displayedOperation;
    if (binding == null || operation == null || mainActivity == null) return;

    Long totalBytesValue = operation.getBytesTotal();
    long totalBytes = totalBytesValue == null ? 0 : totalBytesValue;
    if (!isInitialized) {
      chartInit(Math.max(totalBytes, 1));
      setupOperationDrawable();
      isInitialized = true;
    }
    if (totalBytes > 0) {
      binding.progressChart.getXAxis().setAxisMaximum(FileUtils.readableFileSizeFloat(totalBytes));
    }

    for (OperationProgressSampleEntity sample : displayedSamples) {
      if (sample.getSampledAt() <= lastSampledAt) continue;

      float speed = 0;
      if (previousSample != null) {
        long elapsedMillis = sample.getSampledAt() - previousSample.getSampledAt();
        if (elapsedMillis > 0) {
          long completedBytes = sample.getBytesCompleted() - previousSample.getBytesCompleted();
          speed = Math.max(0, completedBytes) * 1000f / elapsedMillis;
        }
      }
      addEntry(
          FileUtils.readableFileSizeFloat(sample.getBytesCompleted()),
          FileUtils.readableFileSizeFloat((long) speed));
      previousSample = sample;
      lastSampledAt = sample.getSampledAt();
    }

    OperationProgressSampleEntity latestSample =
        displayedSamples.isEmpty() ? null : displayedSamples.get(displayedSamples.size() - 1);
    long bytesCompleted =
        latestSample == null ? operation.getBytesCompleted() : latestSample.getBytesCompleted();
    Long itemsTotal =
        latestSample == null ? operation.getItemsTotal() : latestSample.getItemsTotal();
    long itemsCompleted =
        latestSample == null ? operation.getItemsCompleted() : latestSample.getItemsCompleted();
    String currentItem =
        latestSample == null || latestSample.getCurrentItem() == null
            ? operation.getDisplayName()
            : latestSample.getCurrentItem();

    binding.textViewProgressFileName.setText(currentItem);
    binding.textViewProgressBytes.setText(
        HtmlCompat.fromHtml(
            getResources().getString(R.string.written)
                + " <font color='"
                + accentColor
                + "'><i>"
                + Formatter.formatFileSize(getContext(), bytesCompleted)
                + " </font></i>"
                + getResources().getString(R.string.out_of)
                + " <i>"
                + (totalBytesValue == null
                    ? getResources().getString(R.string.unknown)
                    : Formatter.formatFileSize(getContext(), totalBytes))
                + "</i>",
            FROM_HTML_MODE_COMPACT));
    binding.textViewProgressFile.setText(
        HtmlCompat.fromHtml(
            getResources().getString(R.string.processing_file)
                + " <font color='"
                + accentColor
                + "'><i>"
                + itemsCompleted
                + " </font></i>"
                + getResources().getString(R.string.of)
                + " <i>"
                + (itemsTotal == null ? getResources().getString(R.string.unknown) : itemsTotal)
                + "</i>",
            FROM_HTML_MODE_COMPACT));

    float speed = getLatestSpeed();
    binding.textViewProgressSpeed.setText(
        HtmlCompat.fromHtml(
            getResources().getString(R.string.current_speed)
                + ": <font color='"
                + accentColor
                + "'><i>"
                + Formatter.formatFileSize(getContext(), (long) speed)
                + "/s</font></i>",
            FROM_HTML_MODE_COMPACT));

    long startedAt =
        operation.getStartedAt() == null ? operation.getCreatedAt() : operation.getStartedAt();
    long endedAt =
        operation.getFinishedAt() == null ? System.currentTimeMillis() : operation.getFinishedAt();
    long elapsedSeconds = Math.max(0, (endedAt - startedAt) / 1000);
    binding.textViewProgressTimer.setText(
        HtmlCompat.fromHtml(
            getResources().getString(R.string.service_timer)
                + ": <font color='"
                + accentColor
                + "'><i>"
                + Utils.formatTimer(elapsedSeconds)
                + "</font></i>",
            FROM_HTML_MODE_COMPACT));

    OperationState state = operation.getState();
    if (state == OperationState.SUCCEEDED) {
      binding.textViewProgressType.setText(
          operation.getType() == OperationType.ZIP ? R.string.compression_complete : R.string.done);
    } else if (state == OperationState.FAILED) {
      binding.textViewProgressType.setText(R.string.operation_unsuccesful);
      binding.textViewProgressFile.setText(operation.getFailureSummary());
      binding.textViewProgressSpeed.setText("");
    } else if (state == OperationState.CANCELLED) {
      binding.textViewProgressType.setText(R.string.cancelled);
    } else if (operation.getCancellationRequested()) {
      binding.textViewProgressType.setText(R.string.stopping);
    } else {
      binding.textViewProgressType.setText(operationTitle(operation.getType()));
    }

    boolean canCancel = !state.isTerminal() && !operation.getCancellationRequested();
    binding.deleteButton.setVisibility(canCancel ? View.VISIBLE : View.GONE);
    binding.deleteButton.setEnabled(canCancel);
    binding.deleteButton.setOnClickListener(
        canCancel ? view -> cancelOperation(operation.getOperationId()) : null);
  }

  private float getLatestSpeed() {
    if (displayedSamples.size() < 2) return 0;
    OperationProgressSampleEntity latest = displayedSamples.get(displayedSamples.size() - 1);
    OperationProgressSampleEntity previous = displayedSamples.get(displayedSamples.size() - 2);
    long elapsedMillis = latest.getSampledAt() - previous.getSampledAt();
    if (elapsedMillis <= 0) return 0;
    long completedBytes = latest.getBytesCompleted() - previous.getBytesCompleted();
    return Math.max(0, completedBytes) * 1000f / elapsedMillis;
  }

  private void setupOperationDrawable() {
    boolean isArchive =
        displayedOperation.getType() == OperationType.ZIP
            || displayedOperation.getType() == OperationType.EXTRACT;
    boolean isEncrypt = displayedOperation.getType() == OperationType.ENCRYPT;
    boolean isDecrypt = displayedOperation.getType() == OperationType.DECRYPT;
    if (mainActivity.getAppTheme().equals(AppTheme.DARK)
        || mainActivity.getAppTheme().equals(AppTheme.BLACK)) {
      binding.progressImage.setImageDrawable(
          ContextCompat.getDrawable(
              requireContext(),
              isArchive
                  ? R.drawable.ic_zip_box_white
                  : isEncrypt
                      ? R.drawable.ic_folder_lock_white_36dp
                      : isDecrypt
                          ? R.drawable.ic_folder_lock_open_white_36dp
                          : R.drawable.ic_content_copy_white_36dp));
    } else {
      binding.progressImage.setImageDrawable(
          ContextCompat.getDrawable(
              requireContext(),
              isArchive
                  ? R.drawable.ic_zip_box_grey
                  : isEncrypt
                      ? R.drawable.ic_folder_lock_grey600_36dp
                      : isDecrypt
                          ? R.drawable.ic_folder_lock_open_grey600_36dp
                          : R.drawable.ic_content_copy_grey600_36dp));
    }
  }

  private int operationTitle(OperationType type) {
    if (type == OperationType.MOVE) return R.string.moving;
    if (type == OperationType.COPY) return R.string.copying;
    if (type == OperationType.ENCRYPT) return R.string.crypt_encrypting;
    if (type == OperationType.DECRYPT) return R.string.crypt_decrypting;
    if (type == OperationType.EXTRACT) return R.string.extracting;
    return R.string.compressing;
  }

  private void cancelOperation(String operationId) {
    Intent intent =
        new Intent(requireContext(), OperationCancellationReceiver.class)
            .setAction(OperationCancellationReceiver.ACTION_CANCEL_OPERATION)
            .putExtra(OperationCancellationReceiver.EXTRA_OPERATION_ID, operationId);
    requireContext().sendBroadcast(intent);
    binding.deleteButton.setEnabled(false);
    binding.textViewProgressType.setText(R.string.stopping);
  }

  private void resetDisplayedProgress() {
    displayedSamples = new ArrayList<>();
    previousSample = null;
    lastSampledAt = Long.MIN_VALUE;
    isInitialized = false;
    if (binding != null) {
      lineData.clearValues();
      binding.progressChart.clear();
    }
  }

  private void disposeOperationSubscriptions() {
    if (operationSubscription != null) {
      operationSubscription.dispose();
      operationSubscription = null;
    }
    disposeProgressSubscription();
  }

  private void disposeProgressSubscription() {
    if (progressSubscription != null) {
      progressSubscription.dispose();
      progressSubscription = null;
    }
  }

  /**
   * Add a new entry dynamically to the chart, initializes a {@link LineDataSet} if not done so
   *
   * @param xValue the x-axis value, the number of bytes processed till now
   * @param yValue the y-axis value, bytes processed per sec
   */
  private void addEntry(float xValue, float yValue) {
    ILineDataSet dataSet = lineData.getDataSetByIndex(0);

    if (dataSet == null) { // adding set for first time
      dataSet = createDataSet();
      lineData.addDataSet(dataSet);
    }

    dataSet.addEntry(new Entry(xValue, yValue));

    lineData.notifyDataChanged();
    binding.progressChart.notifyDataSetChanged();
    binding.progressChart.invalidate();
  }

  /** Creates an instance for {@link LineDataSet} which will store the entries */
  private LineDataSet createDataSet() {
    LineDataSet lineDataset = new LineDataSet(new ArrayList<Entry>(), null);

    lineDataset.setLineWidth(1.75f);
    lineDataset.setCircleRadius(5f);
    lineDataset.setCircleHoleRadius(2.5f);
    lineDataset.setColor(Color.WHITE);
    lineDataset.setCircleColor(Color.WHITE);
    lineDataset.setHighLightColor(Color.WHITE);
    lineDataset.setDrawValues(false);
    lineDataset.setCircleColorHole(accentColor);

    return lineDataset;
  }

  /**
   * Initialize chart for the first time
   *
   * @param totalBytes maximum value for x-axis
   */
  private void chartInit(long totalBytes) {
    binding.progressChart.setBackgroundColor(accentColor);
    binding.progressChart.getLegend().setEnabled(false);

    // no description text
    binding.progressChart.getDescription().setEnabled(false);

    XAxis xAxis = binding.progressChart.getXAxis();
    YAxis yAxisLeft = binding.progressChart.getAxisLeft();
    binding.progressChart.getAxisRight().setEnabled(false);
    yAxisLeft.setTextColor(Color.WHITE);
    yAxisLeft.setAxisLineColor(Color.TRANSPARENT);
    yAxisLeft.setTypeface(Typeface.DEFAULT_BOLD);
    yAxisLeft.setGridColor(Utils.getColor(getContext(), R.color.white_translucent));

    xAxis.setAxisMaximum(FileUtils.readableFileSizeFloat(totalBytes));
    xAxis.setAxisMinimum(0.0f);
    xAxis.setAxisLineColor(Color.TRANSPARENT);
    xAxis.setGridColor(Color.TRANSPARENT);
    xAxis.setTextColor(Color.WHITE);
    xAxis.setTypeface(Typeface.DEFAULT_BOLD);
    binding.progressChart.setData(lineData);
    binding.progressChart.invalidate();
  }
}

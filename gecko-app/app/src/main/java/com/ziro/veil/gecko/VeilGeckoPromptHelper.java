package com.ziro.veil.gecko;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;

/**
 * Handles standard GeckoSession web prompts (alert, confirm, prompt, select choice, file picker),
 * tracking active dialogs and pending results per session so tab close/teardown never leaks a
 * hanging prompt or AlertDialog.
 */
public class VeilGeckoPromptHelper implements GeckoSession.PromptDelegate {
  private static final String TAG = "VeilGeckoPromptHelper";

  public interface FilePickerLauncher {
    void launchFilePicker(
        @Nullable String[] mimeTypes, boolean allowMultiple, FileCallback callback);
  }

  public interface FileCallback {
    void onFilesSelected(@Nullable Uri[] uris);
  }

  public interface PromptResponseSupplier<T> {
    @Nullable
    T get() throws Throwable;
  }

  /**
   * Thread-safe single-shot completion guard preventing duplicate prompt.confirm()/prompt.dismiss()
   * invocations (e.g. AlertDialog OnDismissListener firing after button onClick already completed
   * the GeckoView BasePrompt).
   */
  public static final class PromptLatch<T> {
    private boolean completed = false;

    public boolean isCompleted() {
      synchronized (this) {
        return completed;
      }
    }

    @Nullable
    public T completeOnce(
        @Nullable PromptResponseSupplier<T> primaryAction,
        @Nullable PromptResponseSupplier<T> fallbackDismiss) {
      synchronized (this) {
        if (completed) {
          return null;
        }
        completed = true;
      }
      if (primaryAction != null) {
        try {
          T res = primaryAction.get();
          if (res != null) {
            return res;
          }
        } catch (Throwable t) {
          Log.w(TAG, "Prompt primary action failed, falling back to dismiss", t);
        }
      }
      if (fallbackDismiss != null) {
        try {
          return fallbackDismiss.get();
        } catch (Throwable t) {
          Log.w(TAG, "Prompt fallback dismiss failed", t);
        }
      }
      return null;
    }

    @Nullable
    public T dismissIfPending(@Nullable PromptResponseSupplier<T> dismissAction) {
      return completeOnce(dismissAction, null);
    }
  }

  private static final class ActivePromptEntry {
    final GeckoSession session;
    final BasePrompt prompt;
    final GeckoResult<PromptResponse> result;
    final PromptLatch<PromptResponse> latch = new PromptLatch<>();
    AlertDialog dialog;

    ActivePromptEntry(
        @NonNull GeckoSession session,
        @NonNull BasePrompt prompt,
        @NonNull GeckoResult<PromptResponse> result) {
      this.session = session;
      this.prompt = prompt;
      this.result = result;
    }
  }

  private final Activity activity;
  private final FilePickerLauncher filePickerLauncher;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());
  private final List<ActivePromptEntry> activePrompts = new ArrayList<>();

  public VeilGeckoPromptHelper(
      @NonNull Activity activity, @NonNull FilePickerLauncher filePickerLauncher) {
    this.activity = activity;
    this.filePickerLauncher = filePickerLauncher;
  }

  @NonNull
  public static String safeChoiceLabel(@Nullable String label) {
    return label != null ? label : "";
  }

  @NonNull
  public static String[] buildChoiceLabels(
      @Nullable List<ChoicePrompt.Choice> flatChoices) {
    if (flatChoices == null || flatChoices.isEmpty()) {
      return new String[0];
    }
    String[] labels = new String[flatChoices.size()];
    for (int i = 0; i < flatChoices.size(); i++) {
      ChoicePrompt.Choice c = flatChoices.get(i);
      labels[i] = safeChoiceLabel(c != null ? c.label : null);
    }
    return labels;
  }

  private boolean isActivityAlive() {
    return activity != null && !activity.isFinishing() && !activity.isDestroyed();
  }

  private void runOnMainThread(@NonNull Runnable action) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      action.run();
    } else {
      mainHandler.post(action);
    }
  }

  private void completePromptWith(
      @NonNull ActivePromptEntry entry,
      @Nullable PromptResponseSupplier<PromptResponse> responseSupplier) {
    synchronized (activePrompts) {
      activePrompts.remove(entry);
    }
    PromptResponse response =
        entry.latch.completeOnce(responseSupplier, () -> entry.prompt.dismiss());
    if (response != null) {
      try {
        entry.result.complete(response);
      } catch (Throwable t) {
        Log.w(TAG, "Failed to complete prompt result", t);
      }
    }
  }

  private void dismissPromptIfPending(@NonNull ActivePromptEntry entry) {
    synchronized (activePrompts) {
      activePrompts.remove(entry);
    }
    PromptResponse response = entry.latch.dismissIfPending(() -> entry.prompt.dismiss());
    if (response != null) {
      try {
        entry.result.complete(response);
      } catch (Throwable t) {
        Log.w(TAG, "Failed to complete dismissed prompt result", t);
      }
    }
  }

  private void registerPendingPrompt(@NonNull ActivePromptEntry entry) {
    synchronized (activePrompts) {
      if (!entry.latch.isCompleted() && !activePrompts.contains(entry)) {
        activePrompts.add(entry);
      }
    }
  }

  private void showTrackedDialog(
      @NonNull ActivePromptEntry entry, @NonNull AlertDialog.Builder builder) {
    if (!isActivityAlive() || entry.latch.isCompleted()) {
      dismissPromptIfPending(entry);
      return;
    }
    registerPendingPrompt(entry);
    builder.setOnCancelListener(d -> dismissPromptIfPending(entry));
    builder.setOnDismissListener(
        d -> {
          synchronized (activePrompts) {
            if (entry.dialog == d) {
              entry.dialog = null;
            }
          }
          dismissPromptIfPending(entry);
        });
    AlertDialog dialog;
    try {
      dialog = builder.create();
    } catch (Throwable t) {
      dismissPromptIfPending(entry);
      return;
    }
    synchronized (activePrompts) {
      if (entry.latch.isCompleted()) {
        return;
      }
      entry.dialog = dialog;
    }
    try {
      dialog.show();
    } catch (Throwable t) {
      synchronized (activePrompts) {
        if (entry.dialog == dialog) {
          entry.dialog = null;
        }
      }
      dismissPromptIfPending(entry);
    }
  }

  public void dismissPromptsForSession(@Nullable final GeckoSession session) {
    if (session == null) return;
    Runnable task =
        () -> {
          List<ActivePromptEntry> toDismiss = new ArrayList<>();
          synchronized (activePrompts) {
            Iterator<ActivePromptEntry> it = activePrompts.iterator();
            while (it.hasNext()) {
              ActivePromptEntry e = it.next();
              if (e.session == session) {
                toDismiss.add(e);
                it.remove();
              }
            }
          }
          for (ActivePromptEntry e : toDismiss) {
            dismissEntryLockedFree(e);
          }
        };
    runOnMainThread(task);
  }

  public void dismissAllPrompts() {
    Runnable task =
        () -> {
          List<ActivePromptEntry> toDismiss;
          synchronized (activePrompts) {
            toDismiss = new ArrayList<>(activePrompts);
            activePrompts.clear();
          }
          for (ActivePromptEntry e : toDismiss) {
            dismissEntryLockedFree(e);
          }
        };
    runOnMainThread(task);
  }

  private void dismissEntryLockedFree(@NonNull ActivePromptEntry entry) {
    AlertDialog d;
    synchronized (activePrompts) {
      d = entry.dialog;
      entry.dialog = null;
    }
    if (d != null) {
      try {
        d.setOnCancelListener(null);
        d.setOnDismissListener(null);
        if (d.isShowing()) {
          d.dismiss();
        }
      } catch (Throwable ignored) {}
    }
    PromptResponse response = entry.latch.dismissIfPending(() -> entry.prompt.dismiss());
    if (response != null) {
      try {
        entry.result.complete(response);
      } catch (Throwable ignored) {}
    }
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onAlertPrompt(
      @NonNull GeckoSession session, @NonNull AlertPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    registerPendingPrompt(entry);
    runOnMainThread(
        () -> {
          if (!isActivityAlive() || entry.latch.isCompleted()) {
            dismissPromptIfPending(entry);
            return;
          }
          try {
            AlertDialog.Builder builder =
                new AlertDialog.Builder(activity)
                    .setTitle(
                        prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "提示")
                    .setMessage(prompt.message != null ? prompt.message : "")
                    .setPositiveButton("确定", (d, w) -> dismissPromptIfPending(entry));
            showTrackedDialog(entry, builder);
          } catch (Throwable t) {
            dismissPromptIfPending(entry);
          }
        });
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onButtonPrompt(
      @NonNull GeckoSession session, @NonNull ButtonPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    registerPendingPrompt(entry);
    runOnMainThread(
        () -> {
          if (!isActivityAlive() || entry.latch.isCompleted()) {
            dismissPromptIfPending(entry);
            return;
          }
          try {
            AlertDialog.Builder builder =
                new AlertDialog.Builder(activity)
                    .setTitle(
                        prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "确认")
                    .setMessage(prompt.message != null ? prompt.message : "")
                    .setPositiveButton(
                        "确定",
                        (d, w) ->
                            completePromptWith(
                                entry, () -> prompt.confirm(ButtonPrompt.Type.POSITIVE)))
                    .setNegativeButton(
                        "取消",
                        (d, w) ->
                            completePromptWith(
                                entry, () -> prompt.confirm(ButtonPrompt.Type.NEGATIVE)));
            showTrackedDialog(entry, builder);
          } catch (Throwable t) {
            dismissPromptIfPending(entry);
          }
        });
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onTextPrompt(
      @NonNull GeckoSession session, @NonNull TextPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    registerPendingPrompt(entry);
    runOnMainThread(
        () -> {
          if (!isActivityAlive() || entry.latch.isCompleted()) {
            dismissPromptIfPending(entry);
            return;
          }
          try {
            EditText input = new EditText(activity);
            if (prompt.defaultValue != null) {
              input.setText(prompt.defaultValue);
            }
            int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
            LinearLayout box = new LinearLayout(activity);
            box.setPadding(pad, pad / 2, pad, 0);
            box.addView(
                input,
                new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            AlertDialog.Builder builder =
                new AlertDialog.Builder(activity)
                    .setTitle(
                        prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "输入")
                    .setMessage(prompt.message != null ? prompt.message : "")
                    .setView(box)
                    .setPositiveButton(
                        "确定",
                        (d, w) ->
                            completePromptWith(
                                entry,
                                () ->
                                    prompt.confirm(
                                        input.getText() != null
                                            ? input.getText().toString()
                                            : "")))
                    .setNegativeButton("取消", (d, w) -> dismissPromptIfPending(entry));
            showTrackedDialog(entry, builder);
          } catch (Throwable t) {
            dismissPromptIfPending(entry);
          }
        });
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onChoicePrompt(
      @NonNull GeckoSession session, @NonNull ChoicePrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    List<ChoicePrompt.Choice> flatChoices = new ArrayList<>();
    if (prompt.choices != null) {
      for (ChoicePrompt.Choice c : prompt.choices) {
        if (c == null || c.separator) continue;
        if (c.items != null && c.items.length > 0) {
          for (ChoicePrompt.Choice sub : c.items) {
            if (sub != null && !sub.separator) flatChoices.add(sub);
          }
        } else {
          flatChoices.add(c);
        }
      }
    }
    if (flatChoices.isEmpty()) {
      try {
        result.complete(prompt.dismiss());
      } catch (Throwable ignored) {}
      return result;
    }
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    registerPendingPrompt(entry);
    final String[] labels = buildChoiceLabels(flatChoices);
    final boolean[] checked = new boolean[flatChoices.size()];
    for (int i = 0; i < flatChoices.size(); i++) {
      checked[i] = flatChoices.get(i).selected;
    }

    runOnMainThread(
        () -> {
          if (!isActivityAlive() || entry.latch.isCompleted()) {
            dismissPromptIfPending(entry);
            return;
          }
          try {
            AlertDialog.Builder builder =
                new AlertDialog.Builder(activity)
                    .setTitle(
                        prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "选择");

            if (prompt.type == ChoicePrompt.Type.MULTIPLE) {
              builder.setMultiChoiceItems(
                  labels,
                  checked,
                  (d, which, isChecked) -> {
                    if (which >= 0 && which < checked.length) {
                      checked[which] = isChecked;
                    }
                  });
              builder.setPositiveButton(
                  "确定",
                  (d, w) ->
                      completePromptWith(
                          entry,
                          () -> {
                            List<String> selectedIds = new ArrayList<>();
                            for (int i = 0; i < flatChoices.size(); i++) {
                              if (checked[i]) {
                                String id = flatChoices.get(i).id;
                                if (id != null) {
                                  selectedIds.add(id);
                                }
                              }
                            }
                            return prompt.confirm(selectedIds.toArray(new String[0]));
                          }));
              builder.setNegativeButton("取消", (d, w) -> dismissPromptIfPending(entry));
            } else {
              builder.setItems(
                  labels,
                  (d, which) -> {
                    if (which >= 0 && which < flatChoices.size()) {
                      ChoicePrompt.Choice chosen = flatChoices.get(which);
                      completePromptWith(entry, () -> prompt.confirm(chosen));
                    } else {
                      dismissPromptIfPending(entry);
                    }
                  });
            }
            showTrackedDialog(entry, builder);
          } catch (Throwable t) {
            dismissPromptIfPending(entry);
          }
        });
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onFilePrompt(
      @NonNull GeckoSession session, @NonNull FilePrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    if (!isActivityAlive()) {
      dismissPromptIfPending(entry);
      return result;
    }
    registerPendingPrompt(entry);
    boolean multiple = prompt.type == FilePrompt.Type.MULTIPLE;
    try {
      filePickerLauncher.launchFilePicker(
          prompt.mimeTypes,
          multiple,
          uris -> {
            if (uris == null || uris.length == 0) {
              dismissPromptIfPending(entry);
              return;
            }
            if (!isActivityAlive() || entry.latch.isCompleted()) {
              dismissPromptIfPending(entry);
              return;
            }
            VeilGeckoFileStager.stageUrisAsync(
                activity,
                uris,
                stagedUris -> {
                  if (entry.latch.isCompleted()) {
                    return;
                  }
                  if (!isActivityAlive()) {
                    dismissPromptIfPending(entry);
                    return;
                  }
                  try {
                    if (session.isOpen()) {
                      session.setActive(true);
                    }
                  } catch (Throwable ignored) {}
                  if (stagedUris == null || stagedUris.length == 0) {
                    dismissPromptIfPending(entry);
                  } else if (multiple) {
                    completePromptWith(entry, () -> prompt.confirm(activity, stagedUris));
                  } else {
                    Uri first = stagedUris[0];
                    if (first == null) {
                      dismissPromptIfPending(entry);
                    } else {
                      completePromptWith(entry, () -> prompt.confirm(activity, first));
                    }
                  }
                });
          });
    } catch (Throwable t) {
      Log.w(TAG, "Failed to launch file picker for Gecko FilePrompt", t);
      dismissPromptIfPending(entry);
    }
    return result;
  }
}

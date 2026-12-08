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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.WeakHashMap;
import java.util.function.BiPredicate;
import org.json.JSONObject;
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

  public interface AutoPromptPolicy {
    boolean shouldAutoHandle(@NonNull GeckoSession session, @NonNull String promptType);
  }

  public static final class DialogEvent {
    @NonNull public final String type;
    @NonNull public final String title;
    @NonNull public final String message;
    @NonNull public final String action;
    public final boolean autoHandled;
    public final long timestampMs;

    public DialogEvent(
        @NonNull String type,
        @Nullable String title,
        @Nullable String message,
        @NonNull String action,
        boolean autoHandled,
        long timestampMs) {
      this.type = type;
      this.title = title != null ? title : "";
      this.message = message != null ? message : "";
      this.action = action;
      this.autoHandled = autoHandled;
      this.timestampMs = timestampMs;
    }

    @NonNull
    public JSONObject toJson() {
      JSONObject obj = new JSONObject();
      try {
        obj.put("type", type);
        obj.put("title", title);
        obj.put("message", message);
        obj.put("action", action);
        obj.put("auto_handled", autoHandled);
        obj.put("timestamp_ms", timestampMs);
      } catch (Exception ignored) {}
      return obj;
    }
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

  private static final int MAX_DIALOG_HISTORY = 20;

  private final Activity activity;
  private final FilePickerLauncher filePickerLauncher;
  @Nullable private final Handler mainHandler;
  private final List<ActivePromptEntry> activePrompts = new ArrayList<>();
  private final Object dialogLock = new Object();
  private final WeakHashMap<GeckoSession, ArrayDeque<DialogEvent>> sessionDialogs =
      new WeakHashMap<>();
  private final ArrayDeque<DialogEvent> globalDialogs = new ArrayDeque<>(MAX_DIALOG_HISTORY);
  @Nullable private volatile AutoPromptPolicy autoPromptPolicy;

  public VeilGeckoPromptHelper(
      @Nullable Activity activity, @Nullable FilePickerLauncher filePickerLauncher) {
    this.activity = activity;
    this.filePickerLauncher = filePickerLauncher;
    Handler h = null;
    try {
      Looper main = Looper.getMainLooper();
      if (main != null) {
        h = new Handler(main);
      }
    } catch (Throwable ignored) {}
    this.mainHandler = h;
  }

  public void setAutoPromptPolicy(@Nullable AutoPromptPolicy policy) {
    this.autoPromptPolicy = policy;
  }

  public void setAutoPromptPredicate(@Nullable BiPredicate<GeckoSession, String> predicate) {
    if (predicate == null) {
      this.autoPromptPolicy = null;
    } else {
      this.autoPromptPolicy = (session, promptType) -> predicate.test(session, promptType);
    }
  }

  public boolean shouldAutoHandle(@Nullable GeckoSession session, @NonNull String promptType) {
    AutoPromptPolicy policy = this.autoPromptPolicy;
    if (session == null || policy == null) {
      return false;
    }
    try {
      return policy.shouldAutoHandle(session, promptType);
    } catch (Throwable t) {
      Log.w(TAG, "AutoPromptPolicy check failed", t);
      return false;
    }
  }

  public void recordDialog(
      @Nullable GeckoSession session,
      @NonNull String type,
      @Nullable String title,
      @Nullable String message,
      @NonNull String action,
      boolean autoHandled) {
    recordDialog(session, type, title, message, action, autoHandled, System.currentTimeMillis());
  }

  public void recordDialog(
      @Nullable GeckoSession session,
      @NonNull String type,
      @Nullable String title,
      @Nullable String message,
      @NonNull String action,
      boolean autoHandled,
      long timestampMs) {
    DialogEvent ev = new DialogEvent(type, title, message, action, autoHandled, timestampMs);
    synchronized (dialogLock) {
      while (globalDialogs.size() >= MAX_DIALOG_HISTORY) {
        globalDialogs.pollFirst();
      }
      globalDialogs.addLast(ev);
      if (session != null) {
        ArrayDeque<DialogEvent> q = sessionDialogs.get(session);
        if (q == null) {
          q = new ArrayDeque<>(MAX_DIALOG_HISTORY);
          sessionDialogs.put(session, q);
        }
        while (q.size() >= MAX_DIALOG_HISTORY) {
          q.pollFirst();
        }
        q.addLast(ev);
      }
    }
  }

  @Nullable
  public DialogEvent getLastDialog(@Nullable GeckoSession session) {
    synchronized (dialogLock) {
      if (session != null) {
        ArrayDeque<DialogEvent> q = sessionDialogs.get(session);
        return (q != null && !q.isEmpty()) ? q.peekLast() : null;
      }
      return globalDialogs.isEmpty() ? null : globalDialogs.peekLast();
    }
  }

  @NonNull
  public List<DialogEvent> getRecentDialogs(@Nullable GeckoSession session, int limit) {
    synchronized (dialogLock) {
      ArrayDeque<DialogEvent> q = session != null ? sessionDialogs.get(session) : globalDialogs;
      if (q == null || q.isEmpty()) {
        return Collections.emptyList();
      }
      int effLimit = limit > 0 ? Math.min(limit, q.size()) : q.size();
      int skip = q.size() - effLimit;
      List<DialogEvent> out = new ArrayList<>(effLimit);
      int idx = 0;
      for (DialogEvent ev : q) {
        if (idx++ >= skip) {
          out.add(ev);
        }
      }
      return out;
    }
  }

  @NonNull
  public List<DialogEvent> consumeRecentDialogs(@Nullable GeckoSession session, int limit) {
    synchronized (dialogLock) {
      ArrayDeque<DialogEvent> q = session != null ? sessionDialogs.get(session) : globalDialogs;
      if (q == null || q.isEmpty()) {
        return Collections.emptyList();
      }
      int effLimit = limit > 0 ? Math.min(limit, q.size()) : q.size();
      List<DialogEvent> out = new ArrayList<>(effLimit);
      if (effLimit >= q.size()) {
        out.addAll(q);
        q.clear();
      } else {
        int skip = q.size() - effLimit;
        Iterator<DialogEvent> it = q.iterator();
        int idx = 0;
        while (it.hasNext()) {
          DialogEvent ev = it.next();
          if (idx++ >= skip) {
            out.add(ev);
            it.remove();
          }
        }
      }
      return out;
    }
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
    try {
      if (mainHandler == null || Looper.myLooper() == Looper.getMainLooper()) {
        action.run();
      } else {
        mainHandler.post(action);
      }
    } catch (Throwable t) {
      action.run();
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
    if (shouldAutoHandle(session, "alert")) {
      recordDialog(session, "alert", prompt.title, prompt.message, "dismissed", true);
      PromptResponse resp = null;
      try {
        resp = prompt.dismiss();
      } catch (Throwable ignored) {}
      return GeckoResult.fromValue(resp);
    }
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
                    .setPositiveButton(
                        "确定",
                        (d, w) -> {
                          recordDialog(
                              session, "alert", prompt.title, prompt.message, "dismissed", false);
                          dismissPromptIfPending(entry);
                        });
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
    if (shouldAutoHandle(session, "confirm")) {
      recordDialog(session, "confirm", prompt.title, prompt.message, "confirmed", true);
      PromptResponse resp = null;
      try {
        resp = prompt.confirm(ButtonPrompt.Type.POSITIVE);
      } catch (Throwable ignored) {}
      return GeckoResult.fromValue(resp);
    }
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
                        (d, w) -> {
                          recordDialog(
                              session, "confirm", prompt.title, prompt.message, "confirmed", false);
                          completePromptWith(
                              entry, () -> prompt.confirm(ButtonPrompt.Type.POSITIVE));
                        })
                    .setNegativeButton(
                        "取消",
                        (d, w) -> {
                          recordDialog(
                              session, "confirm", prompt.title, prompt.message, "dismissed", false);
                          completePromptWith(
                              entry, () -> prompt.confirm(ButtonPrompt.Type.NEGATIVE));
                        });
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
    if (shouldAutoHandle(session, "prompt")) {
      recordDialog(session, "prompt", prompt.title, prompt.message, "dismissed", true);
      PromptResponse resp = null;
      try {
        resp = prompt.dismiss();
      } catch (Throwable ignored) {}
      return GeckoResult.fromValue(resp);
    }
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
                        (d, w) -> {
                          recordDialog(
                              session, "prompt", prompt.title, prompt.message, "confirmed", false);
                          completePromptWith(
                              entry,
                              () ->
                                  prompt.confirm(
                                      input.getText() != null
                                          ? input.getText().toString()
                                          : ""));
                        })
                    .setNegativeButton(
                        "取消",
                        (d, w) -> {
                          recordDialog(
                              session, "prompt", prompt.title, prompt.message, "dismissed", false);
                          dismissPromptIfPending(entry);
                        });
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

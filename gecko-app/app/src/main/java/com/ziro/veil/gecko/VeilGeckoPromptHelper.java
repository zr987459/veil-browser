package com.ziro.veil.gecko;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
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
  public interface FilePickerLauncher {
    void launchFilePicker(
        @Nullable String[] mimeTypes, boolean allowMultiple, FileCallback callback);
  }

  public interface FileCallback {
    void onFilesSelected(@Nullable Uri[] uris);
  }

  private static final class ActivePromptEntry {
    final GeckoSession session;
    final BasePrompt prompt;
    final GeckoResult<PromptResponse> result;
    AlertDialog dialog;
    boolean completed;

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

  private boolean isActivityAlive() {
    return activity != null && !activity.isFinishing() && !activity.isDestroyed();
  }

  private void completePrompt(
      @NonNull ActivePromptEntry entry, @Nullable PromptResponse response) {
    synchronized (activePrompts) {
      if (entry.completed) return;
      entry.completed = true;
      activePrompts.remove(entry);
    }
    try {
      entry.result.complete(response != null ? response : entry.prompt.dismiss());
    } catch (Throwable ignored) {}
  }

  private void showTrackedDialog(
      @NonNull ActivePromptEntry entry, @NonNull AlertDialog.Builder builder) {
    if (!isActivityAlive()) {
      completePrompt(entry, entry.prompt.dismiss());
      return;
    }
    synchronized (activePrompts) {
      if (entry.completed) return;
      activePrompts.add(entry);
    }
    builder.setOnCancelListener(d -> completePrompt(entry, entry.prompt.dismiss()));
    builder.setOnDismissListener(
        d -> {
          synchronized (activePrompts) {
            if (entry.dialog == d) {
              entry.dialog = null;
            }
          }
          completePrompt(entry, entry.prompt.dismiss());
        });
    AlertDialog dialog = builder.create();
    entry.dialog = dialog;
    try {
      dialog.show();
    } catch (Throwable t) {
      entry.dialog = null;
      completePrompt(entry, entry.prompt.dismiss());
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
    if (Looper.myLooper() == Looper.getMainLooper()) {
      task.run();
    } else {
      mainHandler.post(task);
    }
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
    if (Looper.myLooper() == Looper.getMainLooper()) {
      task.run();
    } else {
      mainHandler.post(task);
    }
  }

  private void dismissEntryLockedFree(@NonNull ActivePromptEntry entry) {
    AlertDialog d = entry.dialog;
    entry.dialog = null;
    if (d != null) {
      try {
        d.setOnCancelListener(null);
        d.setOnDismissListener(null);
        if (d.isShowing()) {
          d.dismiss();
        }
      } catch (Throwable ignored) {}
    }
    if (!entry.completed) {
      entry.completed = true;
      try {
        entry.result.complete(entry.prompt.dismiss());
      } catch (Throwable ignored) {}
    }
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onAlertPrompt(
      @NonNull GeckoSession session, @NonNull AlertPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    AlertDialog.Builder builder =
        new AlertDialog.Builder(activity)
            .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "提示")
            .setMessage(prompt.message != null ? prompt.message : "")
            .setPositiveButton("确定", (d, w) -> completePrompt(entry, prompt.dismiss()));
    showTrackedDialog(entry, builder);
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onButtonPrompt(
      @NonNull GeckoSession session, @NonNull ButtonPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    AlertDialog.Builder builder =
        new AlertDialog.Builder(activity)
            .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "确认")
            .setMessage(prompt.message != null ? prompt.message : "")
            .setPositiveButton(
                "确定", (d, w) -> completePrompt(entry, prompt.confirm(ButtonPrompt.Type.POSITIVE)))
            .setNegativeButton(
                "取消", (d, w) -> completePrompt(entry, prompt.confirm(ButtonPrompt.Type.NEGATIVE)));
    showTrackedDialog(entry, builder);
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onTextPrompt(
      @NonNull GeckoSession session, @NonNull TextPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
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
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

    AlertDialog.Builder builder =
        new AlertDialog.Builder(activity)
            .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "输入")
            .setMessage(prompt.message != null ? prompt.message : "")
            .setView(box)
            .setPositiveButton(
                "确定", (d, w) -> completePrompt(entry, prompt.confirm(input.getText().toString())))
            .setNegativeButton("取消", (d, w) -> completePrompt(entry, prompt.dismiss()));
    showTrackedDialog(entry, builder);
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
      result.complete(prompt.dismiss());
      return result;
    }
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    String[] labels = new String[flatChoices.size()];
    boolean[] checked = new boolean[flatChoices.size()];
    for (int i = 0; i < flatChoices.size(); i++) {
      labels[i] = flatChoices.get(i).label;
      checked[i] = flatChoices.get(i).selected;
    }

    AlertDialog.Builder builder =
        new AlertDialog.Builder(activity)
            .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "选择");

    if (prompt.type == ChoicePrompt.Type.MULTIPLE) {
      builder.setMultiChoiceItems(
          labels, checked, (d, which, isChecked) -> checked[which] = isChecked);
      builder.setPositiveButton(
          "确定",
          (d, w) -> {
            List<String> selectedIds = new ArrayList<>();
            for (int i = 0; i < flatChoices.size(); i++) {
              if (checked[i]) selectedIds.add(flatChoices.get(i).id);
            }
            completePrompt(entry, prompt.confirm(selectedIds.toArray(new String[0])));
          });
      builder.setNegativeButton("取消", (d, w) -> completePrompt(entry, prompt.dismiss()));
    } else {
      builder.setItems(
          labels, (d, which) -> completePrompt(entry, prompt.confirm(flatChoices.get(which))));
    }
    showTrackedDialog(entry, builder);
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onFilePrompt(
      @NonNull GeckoSession session, @NonNull FilePrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    ActivePromptEntry entry = new ActivePromptEntry(session, prompt, result);
    synchronized (activePrompts) {
      activePrompts.add(entry);
    }
    boolean multiple = prompt.type == FilePrompt.Type.MULTIPLE;
    filePickerLauncher.launchFilePicker(
        prompt.mimeTypes,
        multiple,
        uris -> {
          if (uris == null || uris.length == 0) {
            completePrompt(entry, prompt.dismiss());
          } else if (multiple) {
            completePrompt(entry, prompt.confirm(activity, uris));
          } else {
            completePrompt(entry, prompt.confirm(activity, uris[0]));
          }
        });
    return result;
  }
}

package com.ziro.veil.gecko;

import android.app.Activity;
import android.net.Uri;
import android.widget.EditText;
import android.widget.LinearLayout;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.ArrayList;
import java.util.List;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;

/**
 * Handles standard GeckoSession web prompts (alert, confirm, prompt, select choice, file picker).
 */
public class VeilGeckoPromptHelper implements GeckoSession.PromptDelegate {
  public interface FilePickerLauncher {
    void launchFilePicker(
        @Nullable String[] mimeTypes, boolean allowMultiple, FileCallback callback);
  }

  public interface FileCallback {
    void onFilesSelected(@Nullable Uri[] uris);
  }

  private final Activity activity;
  private final FilePickerLauncher filePickerLauncher;

  public VeilGeckoPromptHelper(
      @NonNull Activity activity, @NonNull FilePickerLauncher filePickerLauncher) {
    this.activity = activity;
    this.filePickerLauncher = filePickerLauncher;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onAlertPrompt(
      @NonNull GeckoSession session, @NonNull AlertPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    new MaterialAlertDialogBuilder(activity)
        .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "提示")
        .setMessage(prompt.message != null ? prompt.message : "")
        .setPositiveButton("确定", (d, w) -> result.complete(prompt.dismiss()))
        .setOnCancelListener(d -> result.complete(prompt.dismiss()))
        .show();
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onButtonPrompt(
      @NonNull GeckoSession session, @NonNull ButtonPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    new MaterialAlertDialogBuilder(activity)
        .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "确认")
        .setMessage(prompt.message != null ? prompt.message : "")
        .setPositiveButton(
            "确定", (d, w) -> result.complete(prompt.confirm(ButtonPrompt.Type.POSITIVE)))
        .setNegativeButton(
            "取消", (d, w) -> result.complete(prompt.confirm(ButtonPrompt.Type.NEGATIVE)))
        .setOnCancelListener(d -> result.complete(prompt.dismiss()))
        .show();
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onTextPrompt(
      @NonNull GeckoSession session, @NonNull TextPrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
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

    new MaterialAlertDialogBuilder(activity)
        .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "输入")
        .setMessage(prompt.message != null ? prompt.message : "")
        .setView(box)
        .setPositiveButton(
            "确定", (d, w) -> result.complete(prompt.confirm(input.getText().toString())))
        .setNegativeButton("取消", (d, w) -> result.complete(prompt.dismiss()))
        .setOnCancelListener(d -> result.complete(prompt.dismiss()))
        .show();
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
    String[] labels = new String[flatChoices.size()];
    boolean[] checked = new boolean[flatChoices.size()];
    for (int i = 0; i < flatChoices.size(); i++) {
      labels[i] = flatChoices.get(i).label;
      checked[i] = flatChoices.get(i).selected;
    }

    MaterialAlertDialogBuilder builder =
        new MaterialAlertDialogBuilder(activity)
            .setTitle(prompt.title != null && !prompt.title.isEmpty() ? prompt.title : "选择")
            .setOnCancelListener(d -> result.complete(prompt.dismiss()));

    if (prompt.type == ChoicePrompt.Type.MULTIPLE) {
      builder.setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked);
      builder.setPositiveButton(
          "确定",
          (d, w) -> {
            List<String> selectedIds = new ArrayList<>();
            for (int i = 0; i < flatChoices.size(); i++) {
              if (checked[i]) selectedIds.add(flatChoices.get(i).id);
            }
            result.complete(prompt.confirm(selectedIds.toArray(new String[0])));
          });
      builder.setNegativeButton("取消", (d, w) -> result.complete(prompt.dismiss()));
    } else {
      builder.setItems(
          labels,
          (d, which) -> result.complete(prompt.confirm(flatChoices.get(which))));
    }
    builder.show();
    return result;
  }

  @Override
  @Nullable
  public GeckoResult<PromptResponse> onFilePrompt(
      @NonNull GeckoSession session, @NonNull FilePrompt prompt) {
    GeckoResult<PromptResponse> result = new GeckoResult<>();
    boolean multiple = prompt.type == FilePrompt.Type.MULTIPLE;
    filePickerLauncher.launchFilePicker(
        prompt.mimeTypes,
        multiple,
        uris -> {
          if (uris == null || uris.length == 0) {
            result.complete(prompt.dismiss());
          } else if (multiple) {
            result.complete(prompt.confirm(activity, uris));
          } else {
            result.complete(prompt.confirm(activity, uris[0]));
          }
        });
    return result;
  }
}

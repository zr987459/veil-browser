package com.ziro.veil.gecko;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Dialogs for creating, editing, configuring per-container proxies,
 * clearing Gecko context storage, and deleting containers.
 */
public final class VeilGeckoContainerDialog {
  public interface Callback {
    void onContainerCreated(@NonNull VeilGeckoContainer container);
    void onContainerUpdated(@NonNull VeilGeckoContainer container);
    void onClearContainerData(@NonNull VeilGeckoContainer container);
    void onDeleteContainer(@NonNull VeilGeckoContainer container);
  }

  private VeilGeckoContainerDialog() {}

  public static void showCreateDialog(
      @NonNull Activity activity,
      @NonNull VeilGeckoContainerStore store,
      @NonNull Callback callback) {
    float density = activity.getResources().getDisplayMetrics().density;
    int pad = Math.round(16 * density);

    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(pad, Math.round(8 * density), pad, 0);

    EditText nameInput = new EditText(activity);
    nameInput.setHint("容器名称（如：Google 美区、工作、购物）");
    root.addView(nameInput);

    final int[] selectedColor = {
      VeilGeckoContainer.PALETTE[store.getAll().size() % VeilGeckoContainer.PALETTE.length]
    };
    root.addView(buildColorRow(activity, selectedColor, density));

    EditText proxyUrlInput = new EditText(activity);
    proxyUrlInput.setHint("可选代理（如 socks5://127.0.0.1:1080 或留空直连）");
    proxyUrlInput.setTextSize(13);
    root.addView(proxyUrlInput);

    new MaterialAlertDialogBuilder(activity)
        .setTitle("新建隔离容器")
        .setView(root)
        .setPositiveButton(
            "创建",
            (d, w) -> {
              String name = nameInput.getText().toString().trim();
              VeilGeckoContainer created = store.createContainer(name, selectedColor[0]);
              String rawProxy = proxyUrlInput.getText().toString().trim();
              if (!rawProxy.isEmpty()) {
                try {
                  created.applyProxyUrl(rawProxy);
                } catch (Exception e) {
                  Toast.makeText(activity, "代理格式无效，已设为直连: " + e.getMessage(), Toast.LENGTH_LONG)
                      .show();
                }
              }
              callback.onContainerCreated(created);
            })
        .setNegativeButton("取消", null)
        .show();
  }

  public static void showEditDialog(
      @NonNull Activity activity,
      @NonNull VeilGeckoContainer container,
      @NonNull Callback callback) {
    float density = activity.getResources().getDisplayMetrics().density;
    int pad = Math.round(16 * density);

    ScrollView scroll = new ScrollView(activity);
    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(pad, Math.round(8 * density), pad, Math.round(8 * density));

    TextView nameLabel = label(activity, "容器名称", density);
    root.addView(nameLabel);
    EditText nameInput = new EditText(activity);
    nameInput.setText(container.name);
    root.addView(nameInput);

    final int[] selectedColor = {container.color};
    root.addView(buildColorRow(activity, selectedColor, density));

    // Proxy section
    root.addView(label(activity, "容器独立代理（与其它容器并行隔离）", density));
    Spinner typeSpinner = new Spinner(activity);
    String[] typeLabels = {"直连（不使用代理）", "HTTP / HTTPS 代理", "SOCKS5 代理"};
    ArrayAdapter<String> adapter =
        new ArrayAdapter<>(activity, android.R.layout.simple_spinner_dropdown_item, typeLabels);
    typeSpinner.setAdapter(adapter);
    if (VeilGeckoContainer.PROXY_HTTP.equalsIgnoreCase(container.proxyType)) {
      typeSpinner.setSelection(1);
    } else if (VeilGeckoContainer.PROXY_SOCKS5.equalsIgnoreCase(container.proxyType)) {
      typeSpinner.setSelection(2);
    } else {
      typeSpinner.setSelection(0);
    }
    root.addView(typeSpinner);

    EditText hostInput = new EditText(activity);
    hostInput.setHint("代理主机 IP / 域名（如 127.0.0.1）");
    hostInput.setText(container.proxyHost);
    root.addView(hostInput);

    EditText portInput = new EditText(activity);
    portInput.setHint("端口（如 1080 或 7890）");
    portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
    if (container.proxyPort > 0) {
      portInput.setText(String.valueOf(container.proxyPort));
    }
    root.addView(portInput);

    EditText userInput = new EditText(activity);
    userInput.setHint("用户名（可选）");
    userInput.setText(container.proxyUser);
    root.addView(userInput);

    EditText passInput = new EditText(activity);
    passInput.setHint("密码（可选）");
    passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    passInput.setText(container.proxyPass);
    root.addView(passInput);

    // Quick-parse proxy URI row
    EditText quickUriInput = new EditText(activity);
    quickUriInput.setHint("快捷粘贴：socks5://user:pass@host:port");
    quickUriInput.setTextSize(12);
    root.addView(quickUriInput);

    Button applyQuickBtn = new Button(activity);
    applyQuickBtn.setText("解析并填充代理");
    applyQuickBtn.setTextSize(12);
    applyQuickBtn.setOnClickListener(
        v -> {
          try {
            VeilGeckoContainer tmp = new VeilGeckoContainer("tmp", "tmp", 0);
            tmp.applyProxyUrl(quickUriInput.getText().toString());
            if (VeilGeckoContainer.PROXY_SOCKS5.equals(tmp.proxyType)) {
              typeSpinner.setSelection(2);
            } else if (VeilGeckoContainer.PROXY_HTTP.equals(tmp.proxyType)) {
              typeSpinner.setSelection(1);
            } else {
              typeSpinner.setSelection(0);
            }
            hostInput.setText(tmp.proxyHost);
            portInput.setText(tmp.proxyPort > 0 ? String.valueOf(tmp.proxyPort) : "");
            userInput.setText(tmp.proxyUser);
            passInput.setText(tmp.proxyPass);
            Toast.makeText(activity, "已填充代理参数", Toast.LENGTH_SHORT).show();
          } catch (Exception e) {
            Toast.makeText(activity, "解析失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
          }
        });
    root.addView(applyQuickBtn);

    CheckBox desktopBox = new CheckBox(activity);
    desktopBox.setText("默认使用桌面版 User-Agent");
    desktopBox.setChecked(container.desktopMode);
    root.addView(desktopBox);

    Button clearDataBtn = new Button(activity);
    clearDataBtn.setText("🧹 清除此容器 Cookie 与本地存储");
    clearDataBtn.setTextColor(0xFFB45309);
    root.addView(clearDataBtn);

    Button deleteBtn = null;
    if (!VeilGeckoContainer.DEFAULT_ID.equals(container.id)) {
      deleteBtn = new Button(activity);
      deleteBtn.setText("🗑 删除此容器");
      deleteBtn.setTextColor(0xFFDC2626);
      root.addView(deleteBtn);
    }

    scroll.addView(root);

    androidx.appcompat.app.AlertDialog dialog =
        new MaterialAlertDialogBuilder(activity)
            .setTitle("容器设置 · " + container.name)
            .setView(scroll)
            .setPositiveButton(
                "保存",
                (d, w) -> {
                  String newName = nameInput.getText().toString().trim();
                  if (!newName.isEmpty()) container.name = newName;
                  container.color = selectedColor[0];
                  container.desktopMode = desktopBox.isChecked();

                  int sel = typeSpinner.getSelectedItemPosition();
                  if (sel == 1) {
                    container.proxyType = VeilGeckoContainer.PROXY_HTTP;
                  } else if (sel == 2) {
                    container.proxyType = VeilGeckoContainer.PROXY_SOCKS5;
                  } else {
                    container.proxyType = VeilGeckoContainer.PROXY_DIRECT;
                  }
                  container.proxyHost = hostInput.getText().toString().trim();
                  String portStr = portInput.getText().toString().trim();
                  int port = 0;
                  try {
                    if (!portStr.isEmpty()) port = Integer.parseInt(portStr);
                  } catch (NumberFormatException ignored) {
                  }
                  container.proxyPort = (port > 0 && port <= 65535) ? port : 0;
                  container.proxyUser = userInput.getText().toString().trim();
                  container.proxyPass = passInput.getText().toString();
                  if (container.proxyHost.isEmpty() || container.proxyPort <= 0) {
                    container.proxyType = VeilGeckoContainer.PROXY_DIRECT;
                  }
                  callback.onContainerUpdated(container);
                })
            .setNegativeButton("取消", null)
            .show();

    clearDataBtn.setOnClickListener(
        v -> {
          dialog.dismiss();
          callback.onClearContainerData(container);
        });
    if (deleteBtn != null) {
      deleteBtn.setOnClickListener(
          v -> {
            dialog.dismiss();
            callback.onDeleteContainer(container);
          });
    }
  }

  private static TextView label(Activity activity, String text, float density) {
    TextView tv = new TextView(activity);
    tv.setText(text);
    tv.setTextSize(12);
    tv.setTypeface(null, Typeface.BOLD);
    tv.setTextColor(0xFF4B5563);
    tv.setPadding(0, Math.round(10 * density), 0, Math.round(4 * density));
    return tv;
  }

  private static View buildColorRow(Activity activity, int[] selectedColor, float density) {
    LinearLayout row = new LinearLayout(activity);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    int padV = Math.round(10 * density);
    row.setPadding(0, padV, 0, padV);

    View[] dots = new View[VeilGeckoContainer.PALETTE.length];
    for (int i = 0; i < VeilGeckoContainer.PALETTE.length; i++) {
      final int color = VeilGeckoContainer.PALETTE[i];
      View dot = new View(activity);
      int size = Math.round(28 * density);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
      lp.rightMargin = Math.round(10 * density);
      dot.setLayoutParams(lp);
      dots[i] = dot;
      updateDotBg(dot, color, color == selectedColor[0], density);
      dot.setOnClickListener(
          v -> {
            selectedColor[0] = color;
            for (int j = 0; j < dots.length; j++) {
              updateDotBg(
                  dots[j],
                  VeilGeckoContainer.PALETTE[j],
                  VeilGeckoContainer.PALETTE[j] == color,
                  density);
            }
          });
      row.addView(dot);
    }
    return row;
  }

  private static void updateDotBg(View dot, int color, boolean selected, float density) {
    GradientDrawable gd = new GradientDrawable();
    gd.setShape(GradientDrawable.OVAL);
    gd.setColor(color);
    gd.setStroke(
        Math.round((selected ? 3 : 1) * density),
        selected ? Color.BLACK : 0xFFD1D5DB);
    dot.setBackground(gd);
  }
}

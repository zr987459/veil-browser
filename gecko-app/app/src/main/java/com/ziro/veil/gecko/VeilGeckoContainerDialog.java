package com.ziro.veil.gecko;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.acid.browser.AcidDialog;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;
import com.acid.browser.VeilProxySubscriptionManager;

/**
 * Veil-styled dialogs for creating, editing, binding Mihomo/HTTP/SOCKS5 proxies,
 * clearing Gecko context storage, and deleting containers.
 */
public final class VeilGeckoContainerDialog {

    public interface NodePickedConsumer {
        void onNodePicked(@NonNull VeilProxySubscriptionManager.ProxyNode node);
    }

    public interface Callback {
        void onContainerCreated(@NonNull VeilGeckoContainer container);
        void onContainerUpdated(@NonNull VeilGeckoContainer container);
        void onClearContainerData(@NonNull VeilGeckoContainer container);
        void onDeleteContainer(@NonNull VeilGeckoContainer container);
        void onPickSubscriptionNode(String currentUri, @NonNull NodePickedConsumer consumer);
    }

    private VeilGeckoContainerDialog() {}

    public static void showCreateDialog(
        @NonNull Activity activity,
        boolean dark,
        @NonNull VeilGeckoContainerStore store,
        @NonNull Callback callback
    ) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);

        final EditText nameInput = styledInput(activity, dark, "容器名称（如：Google 美区、工作、购物）", "");
        root.addView(nameInput);

        final int[] selectedColor = {
            VeilGeckoContainer.PALETTE[store.getAll().size() % VeilGeckoContainer.PALETTE.length]
        };
        root.addView(buildColorRow(activity, dark, selectedColor));

        final EditText proxyUrlInput = styledInput(
            activity, dark, "可选代理 URI（socks5://... 或 vless://...，留空直连）", ""
        );
        root.addView(proxyUrlInput);

        final String[] pickedNodeUri = { "" };
        final String[] pickedNodeName = { "" };
        final TextView pickNodeBtn = pillBtn(activity, dark, "🌐 从订阅节点选择（支持 Mihomo 全协议）", AcidTheme.accent(dark));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pLp.topMargin = AcidTheme.dp(activity, 8);
        pickNodeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                callback.onPickSubscriptionNode(pickedNodeUri[0], new NodePickedConsumer() {
                    @Override
                    public void onNodePicked(@NonNull VeilProxySubscriptionManager.ProxyNode node) {
                        pickedNodeUri[0] = node.toVeilNodeUri();
                        pickedNodeName[0] = node.name;
                        proxyUrlInput.setText(pickedNodeUri[0]);
                        pickNodeBtn.setText(AcidLocale.tr("已选节点: ") + node.name);
                    }
                });
            }
        });
        root.addView(pickNodeBtn, pLp);

        new AcidDialog(activity, dark)
            .setTitle("新建隔离容器")
            .setCustomView(root)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog dialog) {
                    String name = nameInput.getText() != null ? nameInput.getText().toString().trim() : "";
                    VeilGeckoContainer created = store.createContainer(name, selectedColor[0]);
                    String rawProxy = proxyUrlInput.getText() != null ? proxyUrlInput.getText().toString().trim() : "";
                    if (!rawProxy.isEmpty()) {
                        try {
                            created.applyProxyUrl(rawProxy);
                            if (!pickedNodeName[0].isEmpty()) {
                                created.proxyNodeName = pickedNodeName[0];
                            }
                        } catch (Exception e) {
                            AcidFeedback.error(activity, AcidLocale.tr("代理格式无效，已设为直连: ") + e.getMessage());
                        }
                    }
                    callback.onContainerCreated(created);
                    return true;
                }
            })
            .show();
    }

    public static void showEditDialog(
        @NonNull Activity activity,
        boolean dark,
        @NonNull VeilGeckoContainer container,
        @NonNull Callback callback
    ) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);

        root.addView(label(activity, dark, "容器名称"));
        final EditText nameInput = styledInput(activity, dark, "容器名称", container.name);
        root.addView(nameInput);

        final int[] selectedColor = { container.color };
        root.addView(buildColorRow(activity, dark, selectedColor));

        // Mihomo subscription node quick bind
        root.addView(label(activity, dark, "容器独立代理（与其它容器并行隔离）"));

        final String[] mihomoUriDraft = { container.isMihomoNodeBound() ? container.proxyUri : "" };
        final String[] mihomoNameDraft = { container.isMihomoNodeBound() ? container.proxyNodeName : "" };

        final TextView mihomoStatus = new TextView(activity);
        mihomoStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        mihomoStatus.setTextColor(AcidTheme.muted(dark));
        mihomoStatus.setPadding(0, 0, 0, AcidTheme.dp(activity, 6));
        if (!mihomoUriDraft[0].isEmpty()) {
            mihomoStatus.setText(AcidLocale.tr("当前订阅节点: ") + (mihomoNameDraft[0].isEmpty() ? container.getMaskedProxyLabel() : mihomoNameDraft[0]));
            mihomoStatus.setTextColor(AcidTheme.accent(dark));
        } else {
            mihomoStatus.setText(AcidLocale.tr("当前模式: ") + container.getMaskedProxyLabel());
        }
        root.addView(mihomoStatus);

        final Spinner typeSpinner = new Spinner(activity);
        String[] typeLabels = {
            AcidLocale.tr("直连（不使用代理）"),
            AcidLocale.tr("HTTP / HTTPS 代理"),
            AcidLocale.tr("SOCKS5 代理"),
            AcidLocale.tr("Mihomo 订阅节点")
        };
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
            activity, android.R.layout.simple_spinner_dropdown_item, typeLabels
        );
        typeSpinner.setAdapter(adapter);
        if (container.isMihomoNodeBound()) {
            typeSpinner.setSelection(3);
        } else if (VeilGeckoContainer.PROXY_HTTP.equalsIgnoreCase(container.proxyType)) {
            typeSpinner.setSelection(1);
        } else if (VeilGeckoContainer.PROXY_SOCKS5.equalsIgnoreCase(container.proxyType)) {
            typeSpinner.setSelection(2);
        } else {
            typeSpinner.setSelection(0);
        }
        root.addView(typeSpinner);

        final TextView pickNodeBtn = pillBtn(activity, dark, "🌐 从订阅节点选择（VLESS / VMess / Trojan / SS / HY2 / TUIC）", AcidTheme.accent(dark));
        LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pickLp.topMargin = AcidTheme.dp(activity, 6);
        pickLp.bottomMargin = AcidTheme.dp(activity, 8);
        root.addView(pickNodeBtn, pickLp);

        final EditText hostInput = styledInput(activity, dark, "手动代理主机 IP / 域名（如 127.0.0.1）", container.proxyHost);
        root.addView(hostInput);

        final EditText portInput = styledInput(
            activity, dark, "端口（如 1080 或 7890）",
            container.proxyPort > 0 ? String.valueOf(container.proxyPort) : ""
        );
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        portLp.topMargin = AcidTheme.dp(activity, 6);
        root.addView(portInput, portLp);

        final EditText userInput = styledInput(activity, dark, "用户名（可选）", container.proxyUser);
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        uLp.topMargin = AcidTheme.dp(activity, 6);
        root.addView(userInput, uLp);

        final EditText passInput = styledInput(activity, dark, "密码（可选）", container.proxyPass);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pwLp.topMargin = AcidTheme.dp(activity, 6);
        root.addView(passInput, pwLp);

        final EditText quickUriInput = styledInput(activity, dark, "快捷粘贴：socks5://... 或 vless://...", "");
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        qLp.topMargin = AcidTheme.dp(activity, 6);
        root.addView(quickUriInput, qLp);

        TextView applyQuickBtn = pillBtn(activity, dark, "解析并填充代理", AcidTheme.COLOR_BLUE);
        LinearLayout.LayoutParams aqLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        aqLp.topMargin = AcidTheme.dp(activity, 6);
        applyQuickBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    VeilGeckoContainer tmp = new VeilGeckoContainer("tmp", "tmp", 0);
                    tmp.applyProxyUrl(quickUriInput.getText().toString());
                    if (tmp.isMihomoNodeBound()) {
                        typeSpinner.setSelection(3);
                        mihomoUriDraft[0] = tmp.proxyUri;
                        mihomoNameDraft[0] = tmp.proxyNodeName;
                        mihomoStatus.setText(AcidLocale.tr("已解析 Mihomo 节点: ") + tmp.getMaskedProxyLabel());
                        mihomoStatus.setTextColor(AcidTheme.accent(dark));
                    } else if (VeilGeckoContainer.PROXY_SOCKS5.equals(tmp.proxyType)) {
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
                    AcidFeedback.info(activity, AcidLocale.tr("已填充代理参数"));
                } catch (Exception e) {
                    AcidFeedback.error(activity, AcidLocale.tr("解析失败: ") + e.getMessage());
                }
            }
        });
        root.addView(applyQuickBtn, aqLp);

        final CheckBox desktopBox = new CheckBox(activity);
        desktopBox.setText(AcidLocale.tr("默认使用桌面版 User-Agent"));
        desktopBox.setTextColor(AcidTheme.text(dark));
        desktopBox.setChecked(container.desktopMode);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        dLp.topMargin = AcidTheme.dp(activity, 10);
        root.addView(desktopBox, dLp);

        TextView clearDataBtn = pillBtn(activity, dark, "🧹 清除此容器 Cookie 与本地存储", AcidTheme.COLOR_AMBER);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        clLp.topMargin = AcidTheme.dp(activity, 8);
        root.addView(clearDataBtn, clLp);

        TextView deleteBtn = null;
        if (!VeilGeckoContainer.DEFAULT_ID.equals(container.id)) {
            deleteBtn = pillBtn(activity, dark, "🗑 删除此容器", AcidTheme.COLOR_RED);
            LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            );
            dlLp.topMargin = AcidTheme.dp(activity, 8);
            root.addView(deleteBtn, dlLp);
        }

        scroll.addView(root);

        final AcidDialog dialog = new AcidDialog(activity, dark)
            .setTitle(AcidLocale.tr("容器设置 · ") + container.name)
            .setCustomView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", new AcidDialog.OnActionListener() {
                @Override
                public boolean onAction(Dialog d) {
                    String newName = nameInput.getText() != null ? nameInput.getText().toString().trim() : "";
                    if (!newName.isEmpty()) container.name = newName;
                    container.color = selectedColor[0];
                    container.desktopMode = desktopBox.isChecked();

                    int sel = typeSpinner.getSelectedItemPosition();
                    if (sel == 3 && !mihomoUriDraft[0].isEmpty()) {
                        container.proxyType = VeilGeckoContainer.PROXY_MIHOMO;
                        container.proxyUri = mihomoUriDraft[0];
                        container.proxyNodeName = mihomoNameDraft[0];
                    } else if (sel == 1 || sel == 2) {
                        container.proxyType = (sel == 1)
                            ? VeilGeckoContainer.PROXY_HTTP
                            : VeilGeckoContainer.PROXY_SOCKS5;
                        container.proxyUri = "";
                        container.proxyNodeName = "";
                        container.proxyHost = hostInput.getText().toString().trim();
                        String portStr = portInput.getText().toString().trim();
                        int port = 0;
                        try {
                            if (!portStr.isEmpty()) port = Integer.parseInt(portStr);
                        } catch (NumberFormatException ignored) {}
                        container.proxyPort = (port > 0 && port <= 65535) ? port : 0;
                        container.proxyUser = userInput.getText().toString().trim();
                        container.proxyPass = passInput.getText().toString();
                        if (container.proxyHost.isEmpty() || container.proxyPort <= 0) {
                            container.proxyType = VeilGeckoContainer.PROXY_DIRECT;
                        }
                    } else {
                        container.proxyType = VeilGeckoContainer.PROXY_DIRECT;
                        container.proxyUri = "";
                        container.proxyNodeName = "";
                        container.proxyHost = "";
                        container.proxyPort = 0;
                    }
                    callback.onContainerUpdated(container);
                    return true;
                }
            });

        pickNodeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                callback.onPickSubscriptionNode(mihomoUriDraft[0], new NodePickedConsumer() {
                    @Override
                    public void onNodePicked(@NonNull VeilProxySubscriptionManager.ProxyNode node) {
                        mihomoUriDraft[0] = node.toVeilNodeUri();
                        mihomoNameDraft[0] = node.name;
                        typeSpinner.setSelection(3);
                        mihomoStatus.setText(AcidLocale.tr("已选订阅节点: ") + node.name);
                        mihomoStatus.setTextColor(AcidTheme.accent(dark));
                    }
                });
            }
        });

        final Dialog[] shownRef = new Dialog[1];
        clearDataBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (shownRef[0] != null) shownRef[0].dismiss();
                callback.onClearContainerData(container);
            }
        });
        if (deleteBtn != null) {
            deleteBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (shownRef[0] != null) shownRef[0].dismiss();
                    callback.onDeleteContainer(container);
                }
            });
        }
        shownRef[0] = dialog.show();
    }

    private static EditText styledInput(Activity activity, boolean dark, String hint, String value) {
        EditText et = new EditText(activity);
        et.setSingleLine(true);
        et.setHint(AcidLocale.tr(hint));
        et.setText(value != null ? value : "");
        et.setHintTextColor(AcidTheme.muted(dark));
        et.setTextColor(AcidTheme.text(dark));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
        et.setPadding(AcidTheme.dp(activity, 12), AcidTheme.dp(activity, 9), AcidTheme.dp(activity, 12), AcidTheme.dp(activity, 9));
        et.setBackground(AcidTheme.pillBg(
            activity, AcidTheme.formInputBg(dark), AcidTheme.border(dark), AcidTheme.RADIUS_CONTROL
        ));
        return et;
    }

    private static TextView pillBtn(Activity activity, boolean dark, String text, int color) {
        TextView tv = new TextView(activity);
        tv.setText(AcidLocale.tr(text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(color);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(AcidTheme.dp(activity, 12), AcidTheme.dp(activity, 8), AcidTheme.dp(activity, 12), AcidTheme.dp(activity, 8));
        tv.setBackground(AcidTheme.interactiveBg(
            activity,
            AcidTheme.softTint(color, dark ? 34 : 18),
            AcidTheme.rowPressed(dark),
            AcidTheme.softTint(color, dark ? 72 : 52),
            AcidTheme.RADIUS_CONTROL
        ));
        return tv;
    }

    private static TextView label(Activity activity, boolean dark, String text) {
        TextView tv = new TextView(activity);
        tv.setText(AcidLocale.tr(text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(AcidTheme.muted(dark));
        tv.setPadding(0, AcidTheme.dp(activity, 10), 0, AcidTheme.dp(activity, 4));
        return tv;
    }

    private static View buildColorRow(Activity activity, boolean dark, final int[] selectedColor) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int padV = AcidTheme.dp(activity, 10);
        row.setPadding(0, padV, 0, padV);

        final View[] dots = new View[VeilGeckoContainer.PALETTE.length];
        for (int i = 0; i < VeilGeckoContainer.PALETTE.length; i++) {
            final int color = VeilGeckoContainer.PALETTE[i];
            View dot = new View(activity);
            int size = AcidTheme.dp(activity, 28);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.rightMargin = AcidTheme.dp(activity, 10);
            dot.setLayoutParams(lp);
            dots[i] = dot;
            updateDotBg(activity, dark, dot, color, color == selectedColor[0]);
            dot.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedColor[0] = color;
                    for (int j = 0; j < dots.length; j++) {
                        updateDotBg(
                            activity, dark, dots[j],
                            VeilGeckoContainer.PALETTE[j],
                            VeilGeckoContainer.PALETTE[j] == color
                        );
                    }
                }
            });
            row.addView(dot);
        }
        return row;
    }

    private static void updateDotBg(Activity activity, boolean dark, View dot, int color, boolean selected) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(color);
        gd.setStroke(
            AcidTheme.dp(activity, selected ? 3 : 1),
            selected ? (dark ? Color.WHITE : Color.BLACK) : AcidTheme.border(dark)
        );
        dot.setBackground(gd);
    }
}

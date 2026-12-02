package com.ziro.veil.gecko;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.appcompat.widget.SwitchCompat;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import java.util.List;
import org.mozilla.geckoview.WebExtension;

/**
 * Bottom sheet UI for Veil Gecko Extension Center:
 * - Installed extensions (open popup panel, enable/disable, uninstall)
 * - Featured curated addons 1-click install (Immersive Translate, uBlock Origin, etc.)
 * - Local .xpi file import & custom .xpi URL install
 */
public class VeilGeckoExtensionsSheet {
  public interface Actions {
    void onPickLocalXpi();
    void onOpenAmoStore();
  }

  private final Activity activity;
  private final VeilGeckoExtensionManager extManager;
  private final Actions actions;
  private final float density;

  private BottomSheetDialog dialog;
  private LinearLayout installedListContainer;
  private LinearLayout featuredListContainer;

  private final VeilGeckoExtensionManager.Listener extListener = this::renderLists;

  public VeilGeckoExtensionsSheet(
      @NonNull Activity activity,
      @NonNull VeilGeckoExtensionManager extManager,
      @NonNull Actions actions) {
    this.activity = activity;
    this.extManager = extManager;
    this.actions = actions;
    this.density = activity.getResources().getDisplayMetrics().density;
  }

  private int dp(int v) {
    return Math.round(v * density);
  }

  public void show() {
    dialog = new BottomSheetDialog(activity);

    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(0xFFF6F8FA);

    // Header
    LinearLayout header = new LinearLayout(activity);
    header.setOrientation(LinearLayout.HORIZONTAL);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(dp(16), dp(14), dp(16), dp(12));
    header.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(activity);
    title.setText("🧩 Firefox 扩展中心");
    title.setTextSize(17);
    title.setTypeface(null, Typeface.BOLD);
    title.setTextColor(0xFF111827);
    header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    TextView amoBtn = new TextView(activity);
    amoBtn.setText("AMO 商店");
    amoBtn.setTextSize(13);
    amoBtn.setTypeface(null, Typeface.BOLD);
    amoBtn.setTextColor(0xFF0F766E);
    amoBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
    amoBtn.setOnClickListener(
        v -> {
          dialog.dismiss();
          actions.onOpenAmoStore();
        });
    header.addView(amoBtn);

    TextView closeBtn = new TextView(activity);
    closeBtn.setText("关闭");
    closeBtn.setTextSize(13);
    closeBtn.setTextColor(0xFF6B7280);
    closeBtn.setPadding(dp(8), dp(6), dp(2), dp(6));
    closeBtn.setOnClickListener(v -> dialog.dismiss());
    header.addView(closeBtn);

    root.addView(header);

    ScrollView scroll = new ScrollView(activity);
    LinearLayout body = new LinearLayout(activity);
    body.setOrientation(LinearLayout.VERTICAL);
    body.setPadding(dp(14), dp(12), dp(14), dp(24));

    // Installed section
    body.addView(buildSectionLabel("已安装扩展"));
    installedListContainer = new LinearLayout(activity);
    installedListContainer.setOrientation(LinearLayout.VERTICAL);
    body.addView(installedListContainer);

    // Featured section
    body.addView(buildSectionLabel("精选推荐 · 官方 XPI 一键直装"));
    featuredListContainer = new LinearLayout(activity);
    featuredListContainer.setOrientation(LinearLayout.VERTICAL);
    body.addView(featuredListContainer);

    // Custom URL & Local XPI section
    body.addView(buildSectionLabel("本地导入 / 自定义 .xpi URL"));
    body.addView(buildCustomInstallCard());

    scroll.addView(body);
    root.addView(
        scroll,
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.78f)));

    dialog.setContentView(root);
    dialog.setOnDismissListener(d -> extManager.removeListener(extListener));
    extManager.addListener(extListener);
    renderLists();

    BottomSheetBehavior<?> behavior = dialog.getBehavior();
    behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    behavior.setSkipCollapsed(true);

    dialog.show();
  }

  private TextView buildSectionLabel(String text) {
    TextView tv = new TextView(activity);
    tv.setText(text);
    tv.setTextSize(12);
    tv.setTypeface(null, Typeface.BOLD);
    tv.setTextColor(0xFF6B7280);
    tv.setPadding(dp(4), dp(10), dp(4), dp(8));
    return tv;
  }

  private GradientDrawable cardBg() {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(Color.WHITE);
    gd.setCornerRadius(dp(14));
    gd.setStroke(dp(1), 0xFFE5E7EB);
    return gd;
  }

  private GradientDrawable pillBg(int fill, int stroke) {
    GradientDrawable gd = new GradientDrawable();
    gd.setColor(fill);
    gd.setCornerRadius(dp(10));
    if (stroke != 0) gd.setStroke(dp(1), stroke);
    return gd;
  }

  private void renderLists() {
    if (installedListContainer == null || featuredListContainer == null) return;
    installedListContainer.removeAllViews();
    featuredListContainer.removeAllViews();

    List<WebExtension> installed = extManager.getUserExtensions();
    if (installed.isEmpty()) {
      TextView empty = new TextView(activity);
      empty.setText("暂无已安装的扩展，点击下方精选扩展或浏览 Firefox AMO 即可一键安装。");
      empty.setTextSize(13);
      empty.setTextColor(0xFF6B7280);
      empty.setPadding(dp(14), dp(14), dp(14), dp(14));
      empty.setBackground(cardBg());
      installedListContainer.addView(empty);
    } else {
      for (WebExtension ext : installed) {
        installedListContainer.addView(buildInstalledRow(ext));
      }
    }

    for (VeilGeckoExtensionManager.FeaturedAddon addon :
        VeilGeckoExtensionManager.FEATURED_ADDONS) {
      featuredListContainer.addView(buildFeaturedRow(addon));
    }
  }

  private View buildInstalledRow(@NonNull WebExtension ext) {
    LinearLayout card = new LinearLayout(activity);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(cardBg());
    card.setPadding(dp(12), dp(12), dp(12), dp(10));
    LinearLayout.LayoutParams cardLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cardLp.bottomMargin = dp(8);
    card.setLayoutParams(cardLp);

    LinearLayout topRow = new LinearLayout(activity);
    topRow.setOrientation(LinearLayout.HORIZONTAL);
    topRow.setGravity(Gravity.CENTER_VERTICAL);

    ImageView icon = new ImageView(activity);
    LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(36), dp(36));
    iconLp.rightMargin = dp(10);
    icon.setBackground(pillBg(0xFFF3F4F6, 0));
    VeilGeckoExtensionManager.loadExtensionIcon(ext, icon, dp(36));
    topRow.addView(icon, iconLp);

    LinearLayout info = new LinearLayout(activity);
    info.setOrientation(LinearLayout.VERTICAL);
    TextView nameTv = new TextView(activity);
    String name = ext.metaData.name != null ? ext.metaData.name : ext.id;
    nameTv.setText(name + "  v" + ext.metaData.version);
    nameTv.setTextSize(14);
    nameTv.setTypeface(null, Typeface.BOLD);
    nameTv.setTextColor(0xFF111827);
    nameTv.setMaxLines(1);
    nameTv.setEllipsize(TextUtils.TruncateAt.END);
    info.addView(nameTv);

    if (ext.metaData.description != null && !ext.metaData.description.isEmpty()) {
      TextView descTv = new TextView(activity);
      descTv.setText(ext.metaData.description);
      descTv.setTextSize(12);
      descTv.setTextColor(0xFF6B7280);
      descTv.setMaxLines(2);
      descTv.setEllipsize(TextUtils.TruncateAt.END);
      info.addView(descTv);
    }
    topRow.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    SwitchCompat toggle = new SwitchCompat(activity);
    toggle.setChecked(ext.metaData.enabled);
    toggle.setOnCheckedChangeListener(
        (btn, checked) -> extManager.setExtensionEnabled(ext, checked));
    topRow.addView(toggle);
    card.addView(topRow);

    // Action buttons row
    LinearLayout actionsRow = new LinearLayout(activity);
    actionsRow.setOrientation(LinearLayout.HORIZONTAL);
    actionsRow.setGravity(Gravity.END);
    actionsRow.setPadding(0, dp(8), 0, 0);

    boolean hasActionOrOptions =
        extManager.getDefaultAction(ext.id) != null
            || (ext.metaData.optionsPageUrl != null && !ext.metaData.optionsPageUrl.isEmpty());
    if (ext.metaData.enabled) {
      TextView openBtn = new TextView(activity);
      openBtn.setText(hasActionOrOptions ? "打开面板 / 设置" : "触发扩展");
      openBtn.setTextSize(12);
      openBtn.setTypeface(null, Typeface.BOLD);
      openBtn.setTextColor(0xFF0F766E);
      openBtn.setBackground(pillBg(0xFFECFDF5, 0xFFA7F3D0));
      openBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
      openBtn.setOnClickListener(
          v -> {
            dialog.dismiss();
            extManager.triggerExtension(ext);
          });
      LinearLayout.LayoutParams openLp =
          new LinearLayout.LayoutParams(
              ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
      openLp.rightMargin = dp(8);
      actionsRow.addView(openBtn, openLp);
    }

    TextView uninstallBtn = new TextView(activity);
    uninstallBtn.setText("卸载");
    uninstallBtn.setTextSize(12);
    uninstallBtn.setTextColor(0xFFDC2626);
    uninstallBtn.setBackground(pillBg(0xFFFEF2F2, 0xFFFECACA));
    uninstallBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
    uninstallBtn.setOnClickListener(v -> extManager.uninstallExtension(ext));
    actionsRow.addView(uninstallBtn);

    card.addView(actionsRow);
    return card;
  }

  private View buildFeaturedRow(@NonNull VeilGeckoExtensionManager.FeaturedAddon addon) {
    LinearLayout card = new LinearLayout(activity);
    card.setOrientation(LinearLayout.HORIZONTAL);
    card.setGravity(Gravity.CENTER_VERTICAL);
    card.setBackground(cardBg());
    card.setPadding(dp(12), dp(11), dp(12), dp(11));
    LinearLayout.LayoutParams cardLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    cardLp.bottomMargin = dp(8);
    card.setLayoutParams(cardLp);

    TextView badge = new TextView(activity);
    badge.setText(addon.badge);
    badge.setTextSize(15);
    badge.setTypeface(null, Typeface.BOLD);
    badge.setTextColor(0xFF0F766E);
    badge.setGravity(Gravity.CENTER);
    badge.setBackground(pillBg(0xFFECFDF5, 0xFFA7F3D0));
    LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(38), dp(38));
    badgeLp.rightMargin = dp(10);
    card.addView(badge, badgeLp);

    LinearLayout info = new LinearLayout(activity);
    info.setOrientation(LinearLayout.VERTICAL);
    TextView titleTv = new TextView(activity);
    titleTv.setText(addon.title);
    titleTv.setTextSize(14);
    titleTv.setTypeface(null, Typeface.BOLD);
    titleTv.setTextColor(0xFF111827);
    info.addView(titleTv);

    TextView descTv = new TextView(activity);
    descTv.setText(addon.description);
    descTv.setTextSize(12);
    descTv.setTextColor(0xFF6B7280);
    info.addView(descTv);
    card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    boolean installed = extManager.isSlugInstalled(addon.slug);
    TextView btn = new TextView(activity);
    btn.setText(installed ? "已安装" : "安装");
    btn.setTextSize(12);
    btn.setTypeface(null, Typeface.BOLD);
    if (installed) {
      btn.setTextColor(0xFF6B7280);
      btn.setBackground(pillBg(0xFFF3F4F6, 0xFFE5E7EB));
    } else {
      btn.setTextColor(Color.WHITE);
      btn.setBackground(pillBg(0xFF0F766E, 0));
      btn.setOnClickListener(
          v -> {
            btn.setEnabled(false);
            btn.setText("安装中");
            extManager.installFromUrl(
                addon.getXpiUrl(),
                addon.title,
                true,
                () -> {
                  btn.setEnabled(true);
                  renderLists();
                });
          });
    }
    btn.setPadding(dp(14), dp(7), dp(14), dp(7));
    card.addView(btn);
    return card;
  }

  private View buildCustomInstallCard() {
    LinearLayout card = new LinearLayout(activity);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(cardBg());
    card.setPadding(dp(12), dp(12), dp(12), dp(12));

    EditText urlInput = new EditText(activity);
    urlInput.setHint("输入 .xpi 直链（https://.../*.xpi）");
    urlInput.setTextSize(13);
    urlInput.setSingleLine(true);
    card.addView(urlInput);

    LinearLayout row = new LinearLayout(activity);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setPadding(0, dp(8), 0, 0);

    Button installUrlBtn = new Button(activity);
    installUrlBtn.setText("安装直链");
    installUrlBtn.setTextSize(12);
    installUrlBtn.setOnClickListener(
        v -> {
          String raw = urlInput.getText().toString().trim();
          if (raw.isEmpty()) {
            Toast.makeText(activity, "请输入 .xpi 链接", Toast.LENGTH_SHORT).show();
            return;
          }
          String slug = VeilGeckoUrlUtils.extractAmoSlug(raw);
          String targetUrl = slug != null ? VeilGeckoUrlUtils.buildAmoLatestXpiUrl(slug) : raw;
          extManager.installFromUrl(targetUrl, slug != null ? slug : "自定义扩展", true, null);
        });
    row.addView(installUrlBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    View spacer = new View(activity);
    row.addView(spacer, new LinearLayout.LayoutParams(dp(8), 1));

    Button localBtn = new Button(activity);
    localBtn.setText("导入本地 .xpi");
    localBtn.setTextSize(12);
    localBtn.setOnClickListener(
        v -> {
          dialog.dismiss();
          actions.onPickLocalXpi();
        });
    row.addView(localBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

    card.addView(row);
    return card;
  }
}

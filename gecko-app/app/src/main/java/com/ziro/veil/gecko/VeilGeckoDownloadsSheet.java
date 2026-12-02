package com.ziro.veil.gecko;

import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.acid.browser.AcidBottomSheetView;
import com.acid.browser.AcidContextMenu;
import com.acid.browser.AcidDialogs;
import com.acid.browser.AcidFeedback;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidTheme;
import com.acid.browser.AcidWidgets;
import com.acid.browser.BrowserDataStore;
import com.acid.browser.download.DownloadItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Veil-styled Downloads Sheet backed by Android {@link DownloadManager} and {@link BrowserDataStore}.
 */
public class VeilGeckoDownloadsSheet extends AcidBottomSheetView {

    private final BrowserDataStore mDataStore;
    private int mCategoryFilter = DownloadItem.CAT_ALL;

    public VeilGeckoDownloadsSheet(Context context, BrowserDataStore dataStore) {
        super(context);
        mDataStore = dataStore;
        setRootPage(buildPage());
    }

    public static long enqueueDownload(
        Context ctx,
        BrowserDataStore dataStore,
        String url,
        String userAgent,
        String contentDisposition,
        String mimeType,
        String suggestedFileName
    ) {
        if (ctx == null || TextUtils.isEmpty(url)) return -1L;
        try {
            String fileName = suggestedFileName;
            if (TextUtils.isEmpty(fileName)) {
                fileName = guessFileName(url, contentDisposition, mimeType);
            }
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return -1L;

            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            if (!TextUtils.isEmpty(mimeType)) req.setMimeType(mimeType);
            if (!TextUtils.isEmpty(userAgent)) req.addRequestHeader("User-Agent", userAgent);
            req.setTitle(fileName);
            req.setDescription(url);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);

            long id = dm.enqueue(req);
            if (dataStore != null) {
                List<DownloadItem> list = dataStore.loadDownloads();
                list.add(0, new DownloadItem(
                    id, fileName, url, mimeType != null ? mimeType : "",
                    0L, 0L, DownloadManager.STATUS_RUNNING, System.currentTimeMillis()
                ));
                dataStore.saveDownloads(list);
            }
            return id;
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static String guessFileName(String url, String contentDisposition, String mimeType) {
        if (!TextUtils.isEmpty(contentDisposition)) {
            int idx = contentDisposition.toLowerCase(Locale.ROOT).indexOf("filename=");
            if (idx >= 0) {
                String part = contentDisposition.substring(idx + 9).trim();
                part = part.replace("\"", "").replace("'", "");
                int semi = part.indexOf(';');
                if (semi > 0) part = part.substring(0, semi).trim();
                if (!part.isEmpty()) return part;
            }
        }
        try {
            Uri uri = Uri.parse(url);
            String seg = uri.getLastPathSegment();
            if (!TextUtils.isEmpty(seg)) {
                if (seg.contains(".")) return seg;
                if (!TextUtils.isEmpty(mimeType)) {
                    String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
                    if (!TextUtils.isEmpty(ext)) return seg + "." + ext;
                }
                return seg;
            }
        } catch (Throwable ignored) {}
        return "download_" + (System.currentTimeMillis() % 100000L);
    }

    @Override
    protected void onResetToRootPage() {
        setRootPage(buildPage());
    }

    @Override
    public void show() {
        setRootPage(buildPage());
        super.show();
    }

    private SheetPage buildPage() {
        return new SheetPage("下载管理", new PageRenderer() {
            @Override
            public void render(LinearLayout pinned, LinearLayout container) {
                final Context ctx = getContext();
                final boolean dark = mIsDarkMode;
                final int accent = AcidTheme.accent(dark);

                List<DownloadItem> items = syncAndLoadDownloads(ctx);

                // Pinned header bar: category chips + clear button
                LinearLayout topActions = new LinearLayout(ctx);
                topActions.setOrientation(LinearLayout.HORIZONTAL);
                topActions.setGravity(Gravity.CENTER_VERTICAL);

                HorizontalScrollView hsv = new HorizontalScrollView(ctx);
                hsv.setHorizontalScrollBarEnabled(false);
                LinearLayout chips = new LinearLayout(ctx);
                chips.setOrientation(LinearLayout.HORIZONTAL);

                final int[] cats = new int[] {
                    DownloadItem.CAT_ALL, DownloadItem.CAT_APK, DownloadItem.CAT_ARCHIVE,
                    DownloadItem.CAT_DOC, DownloadItem.CAT_IMAGE, DownloadItem.CAT_VIDEO, DownloadItem.CAT_AUDIO
                };
                final String[] labels = new String[] {
                    "全部", "安装包", "压缩包", "文档", "图片", "视频", "音频"
                };
                for (int i = 0; i < cats.length; i++) {
                    final int cat = cats[i];
                    boolean active = mCategoryFilter == cat;
                    TextView pill = new TextView(ctx);
                    pill.setText(AcidLocale.tr(labels[i]));
                    pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    pill.setTextColor(active ? AcidTheme.onColor(accent) : AcidTheme.muted(dark));
                    pill.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5));
                    pill.setBackground(AcidTheme.interactiveBg(
                        ctx,
                        active ? accent : AcidTheme.menuItemBg(dark),
                        active ? AcidTheme.adjustPressFill(accent, dark) : AcidTheme.rowPressed(dark),
                        active ? 0 : AcidTheme.border(dark),
                        AcidTheme.RADIUS_PILL
                    ));
                    pill.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mCategoryFilter = cat;
                            refreshActivePage();
                        }
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    if (i > 0) lp.leftMargin = AcidTheme.dp(ctx, 6);
                    chips.addView(pill, lp);
                }
                hsv.addView(chips);
                topActions.addView(hsv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ));

                if (!items.isEmpty()) {
                    TextView clearBtn = new TextView(ctx);
                    clearBtn.setText(AcidLocale.tr("清空"));
                    clearBtn.setTextColor(AcidTheme.COLOR_RED);
                    clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_CAPTION);
                    clearBtn.setPadding(AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5), AcidTheme.dp(ctx, 10), AcidTheme.dp(ctx, 5));
                    clearBtn.setOnClickListener(new OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AcidDialogs.confirmDanger(
                                ctx, dark, "清空下载记录",
                                "确定清空全部下载列表记录吗？（不会删除已保存的文件）",
                                "清空",
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        if (mDataStore != null) mDataStore.clearDownloads();
                                        refreshActivePage();
                                    }
                                }
                            );
                        }
                    });
                    topActions.addView(clearBtn);
                }
                pinned.addView(topActions);

                List<DownloadItem> filtered = new ArrayList<DownloadItem>();
                for (DownloadItem item : items) {
                    if (mCategoryFilter == DownloadItem.CAT_ALL || item.getCategory() == mCategoryFilter) {
                        filtered.add(item);
                    }
                }

                if (filtered.isEmpty()) {
                    LinearLayout empty = AcidWidgets.contentCard(ctx, dark);
                    TextView tv = new TextView(ctx);
                    tv.setText(AcidLocale.tr("暂无下载记录。网页触发文件下载后将自动记录在此处。"));
                    tv.setTextColor(AcidTheme.muted(dark));
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, AcidTheme.SP_BODY);
                    empty.addView(tv);
                    container.addView(empty);
                    return;
                }

                for (final DownloadItem item : filtered) {
                    String statusStr;
                    int statusColor;
                    if (item.status == DownloadManager.STATUS_SUCCESSFUL) {
                        statusStr = "已完成";
                        statusColor = AcidTheme.COLOR_GREEN;
                    } else if (item.status == DownloadManager.STATUS_FAILED) {
                        statusStr = "下载失败";
                        statusColor = AcidTheme.COLOR_RED;
                    } else if (item.status == DownloadManager.STATUS_PAUSED) {
                        statusStr = "已暂停";
                        statusColor = AcidTheme.COLOR_AMBER;
                    } else {
                        statusStr = "下载中";
                        statusColor = accent;
                    }
                    String sub = AcidLocale.tr(statusStr);
                    if (item.contentLength > 0) {
                        sub += " · " + formatSize(item.downloadedBytes) + " / " + formatSize(item.contentLength);
                    } else if (item.downloadedBytes > 0) {
                        sub += " · " + formatSize(item.downloadedBytes);
                    }
                    if (!TextUtils.isEmpty(item.url)) {
                        sub += " · " + item.url;
                    }

                    AcidWidgets.ListRow row = new AcidWidgets.ListRow()
                        .title(item.fileName)
                        .subtitle(sub)
                        .leadingIcon(AcidIcons.ICON_DOWNLOAD, statusColor)
                        .trailingView(AcidWidgets.statusTag(ctx, dark, statusStr, statusColor))
                        .onClick(new OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                openDownload(ctx, item);
                            }
                        })
                        .onLongClick(new View.OnLongClickListener() {
                            @Override
                            public boolean onLongClick(View v) {
                                showItemMenu(ctx, v, item);
                                return true;
                            }
                        });
                    container.addView(row.build(ctx, dark));
                }
            }
        });
    }

    private List<DownloadItem> syncAndLoadDownloads(Context ctx) {
        if (mDataStore == null) return new ArrayList<DownloadItem>();
        List<DownloadItem> list = mDataStore.loadDownloads();
        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm != null && !list.isEmpty()) {
            boolean changed = false;
            for (DownloadItem item : list) {
                if (item.downloadId <= 0) continue;
                Cursor c = null;
                try {
                    c = dm.query(new DownloadManager.Query().setFilterById(item.downloadId));
                    if (c != null && c.moveToFirst()) {
                        int stIdx = c.getColumnIndex(DownloadManager.COLUMN_STATUS);
                        int totIdx = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
                        int dlIdx = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR);
                        int titleIdx = c.getColumnIndex(DownloadManager.COLUMN_TITLE);
                        if (stIdx >= 0) {
                            int st = c.getInt(stIdx);
                            if (st != item.status) { item.status = st; changed = true; }
                        }
                        if (totIdx >= 0) {
                            long tot = c.getLong(totIdx);
                            if (tot > 0 && tot != item.contentLength) { item.contentLength = tot; changed = true; }
                        }
                        if (dlIdx >= 0) {
                            long dl = c.getLong(dlIdx);
                            if (dl != item.downloadedBytes) { item.downloadedBytes = dl; changed = true; }
                        }
                        if (titleIdx >= 0) {
                            String t = c.getString(titleIdx);
                            if (!TextUtils.isEmpty(t) && !t.equals(item.fileName)) { item.fileName = t; changed = true; }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.close();
                }
            }
            if (changed) mDataStore.saveDownloads(list);
        }
        return list;
    }

    private void openDownload(Context ctx, DownloadItem item) {
        if (item.status != DownloadManager.STATUS_SUCCESSFUL) {
            AcidFeedback.info(ctx, AcidLocale.tr("文件尚未下载完成"));
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            Uri uri = dm != null ? dm.getUriForDownloadedFile(item.downloadId) : null;
            if (uri == null) {
                AcidFeedback.error(ctx, AcidLocale.tr("找不到本地下载文件"));
                return;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            String mime = !TextUtils.isEmpty(item.mimeType) ? item.mimeType : "*/*";
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable t) {
            AcidFeedback.error(ctx, AcidLocale.tr("无法打开该文件类型"));
        }
    }

    private void showItemMenu(final Context ctx, View anchor, final DownloadItem item) {
        List<AcidContextMenu.ActionItem> actions = new ArrayList<AcidContextMenu.ActionItem>();
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_DOWNLOAD, "打开文件", new Runnable() {
            @Override
            public void run() {
                openDownload(ctx, item);
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_FILE, "复制链接", new Runnable() {
            @Override
            public void run() {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("url", item.url != null ? item.url : ""));
                }
                AcidFeedback.info(ctx, AcidLocale.tr("已复制下载链接"));
            }
        }));
        actions.add(new AcidContextMenu.ActionItem(AcidIcons.ICON_TRASH, "移除记录", true, new Runnable() {
            @Override
            public void run() {
                if (mDataStore != null) {
                    List<DownloadItem> list = mDataStore.loadDownloads();
                    List<DownloadItem> next = new ArrayList<DownloadItem>();
                    for (DownloadItem d : list) {
                        if (!(d.downloadId == item.downloadId && d.timestamp == item.timestamp)) {
                            next.add(d);
                        }
                    }
                    mDataStore.saveDownloads(next);
                }
                refreshActivePage();
            }
        }));
        AcidContextMenu.showForAnchor(ctx, anchor, mIsDarkMode, item.fileName, actions);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}

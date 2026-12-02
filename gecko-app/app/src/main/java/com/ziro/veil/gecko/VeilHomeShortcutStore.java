package com.ziro.veil.gecko;

import android.content.Context;
import android.util.Log;
import com.acid.browser.AcidIo;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistent repository for customizable Veil Gecko homepage speed-dial shortcuts.
 * Each shortcut can remember a bound containerId.
 */
public class VeilHomeShortcutStore {
  private static final String TAG = "VeilHomeShortcuts";
  public static final String FILE_NAME = "veil_home_shortcuts.json";

  public static final class Shortcut {
    public final String id;
    public String title;
    public String url;
    public String containerId;
    public int accentColor;

    public Shortcut(String id, String title, String url, String containerId, int accentColor) {
      this.id = id;
      this.title = title != null ? title : "";
      this.url = url != null ? url : "";
      this.containerId = VeilGeckoContainer.sanitizeId(containerId);
      this.accentColor = accentColor;
    }

    public JSONObject toJson() {
      JSONObject o = new JSONObject();
      try {
        o.put("id", id);
        o.put("title", title);
        o.put("url", url);
        o.put("containerId", containerId);
        o.put("accentColor", accentColor);
      } catch (Exception ignored) {
      }
      return o;
    }

    public static Shortcut fromJson(JSONObject o) {
      if (o == null) return null;
      String id = o.optString("id", "s_" + System.nanoTime());
      String title = o.optString("title", "");
      String url = o.optString("url", "");
      if (title.isEmpty() || url.isEmpty()) return null;
      String cid = o.optString("containerId", VeilGeckoContainer.DEFAULT_ID);
      int color = o.optInt("accentColor", 0xFF0F766E);
      return new Shortcut(id, title, url, cid, color);
    }
  }

  private final File storageFile;
  private final List<Shortcut> shortcuts = new ArrayList<>();
  private int seq = 1;

  public VeilHomeShortcutStore(Context context) {
    this(new File(context.getApplicationContext().getFilesDir(), FILE_NAME));
  }

  public VeilHomeShortcutStore(File storageFile) {
    this.storageFile = storageFile;
    load();
  }

  public synchronized void load() {
    shortcuts.clear();
    if (storageFile != null && storageFile.exists()) {
      try {
        String raw = AcidIo.readFileUtf8(storageFile);
        JSONObject root = new JSONObject(raw);
        seq = Math.max(1, root.optInt("seq", 1));
        JSONArray arr = root.optJSONArray("shortcuts");
        if (arr != null) {
          for (int i = 0; i < arr.length(); i++) {
            Shortcut s = Shortcut.fromJson(arr.optJSONObject(i));
            if (s != null) shortcuts.add(s);
          }
        }
      } catch (Exception e) {
        Log.w(TAG, "Failed to load shortcuts", e);
      }
    }
    if (shortcuts.isEmpty()) {
      seedDefaults();
    }
  }

  private void seedDefaults() {
    shortcuts.add(new Shortcut("def_1", "Google", "https://www.google.com", VeilGeckoContainer.DEFAULT_ID, 0xFF2563EB));
    shortcuts.add(new Shortcut("def_2", "GitHub", "https://github.com", VeilGeckoContainer.DEFAULT_ID, 0xFF1F2937));
    shortcuts.add(new Shortcut("def_3", "Firefox 扩展", "https://addons.mozilla.org/zh-CN/firefox/", VeilGeckoContainer.DEFAULT_ID, 0xFF0F766E));
    shortcuts.add(new Shortcut("def_4", "ChatGPT", "https://chatgpt.com", VeilGeckoContainer.DEFAULT_ID, 0xFF10B981));
    shortcuts.add(new Shortcut("def_5", "Bilibili", "https://www.bilibili.com", VeilGeckoContainer.DEFAULT_ID, 0xFFEC4899));
    shortcuts.add(new Shortcut("def_6", "知乎", "https://www.zhihu.com", VeilGeckoContainer.DEFAULT_ID, 0xFF0284C7));
    save();
  }

  public synchronized void save() {
    if (storageFile == null) return;
    try {
      JSONObject root = new JSONObject();
      root.put("seq", seq);
      JSONArray arr = new JSONArray();
      for (Shortcut s : shortcuts) {
        arr.put(s.toJson());
      }
      root.put("shortcuts", arr);
      AcidIo.writeFileUtf8(storageFile, root.toString(2));
    } catch (Exception e) {
      Log.w(TAG, "Failed to save shortcuts", e);
    }
  }

  public synchronized List<Shortcut> getAll() {
    return Collections.unmodifiableList(new ArrayList<>(shortcuts));
  }

  public synchronized Shortcut findById(String id) {
    if (id == null) return null;
    for (Shortcut s : shortcuts) {
      if (id.equals(s.id)) return s;
    }
    return null;
  }

  public synchronized Shortcut addShortcut(String title, String url, String containerId, int color) {
    String id = "sc_" + (seq++) + "_" + (System.currentTimeMillis() % 10000);
    Shortcut s = new Shortcut(id, title, url, containerId, color);
    shortcuts.add(s);
    save();
    return s;
  }

  public synchronized boolean updateShortcut(String id, String title, String url, String containerId) {
    Shortcut s = findById(id);
    if (s == null) return false;
    if (title != null && !title.trim().isEmpty()) s.title = title.trim();
    if (url != null && !url.trim().isEmpty()) s.url = url.trim();
    if (containerId != null) s.containerId = VeilGeckoContainer.sanitizeId(containerId);
    save();
    return true;
  }

  public synchronized boolean deleteShortcut(String id) {
    if (id == null) return false;
    for (int i = 0; i < shortcuts.size(); i++) {
      if (id.equals(shortcuts.get(i).id)) {
        shortcuts.remove(i);
        save();
        return true;
      }
    }
    return false;
  }
}

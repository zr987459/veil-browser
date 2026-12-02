package com.ziro.veil.gecko;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Persistent store for Veil Gecko containers and proxy routing payload generation.
 */
public class VeilGeckoContainerStore {
  public static final String STORE_FILENAME = "veil_gecko_containers.json";

  private final List<VeilGeckoContainer> containers = new ArrayList<>();
  private int nextSeq = 1;

  public VeilGeckoContainerStore() {
    ensureDefaultContainer();
  }

  private void ensureDefaultContainer() {
    if (findById(VeilGeckoContainer.DEFAULT_ID) == null) {
      containers.add(
          0,
          new VeilGeckoContainer(
              VeilGeckoContainer.DEFAULT_ID, "默认", VeilGeckoContainer.PALETTE[0]));
    }
  }

  public synchronized List<VeilGeckoContainer> getAll() {
    return Collections.unmodifiableList(new ArrayList<>(containers));
  }

  public synchronized VeilGeckoContainer findById(String id) {
    if (id == null) return null;
    for (VeilGeckoContainer c : containers) {
      if (c.id.equals(id)) return c;
    }
    return null;
  }

  public synchronized VeilGeckoContainer getDefault() {
    ensureDefaultContainer();
    return findById(VeilGeckoContainer.DEFAULT_ID);
  }

  public synchronized VeilGeckoContainer createContainer(String name, int color) {
    String candidate;
    do {
      candidate = "c" + (nextSeq++);
    } while (findById(candidate) != null);
    String finalName =
        (name == null || name.trim().isEmpty()) ? ("容器 " + candidate.toUpperCase()) : name.trim();
    VeilGeckoContainer created = new VeilGeckoContainer(candidate, finalName, color);
    containers.add(created);
    return created;
  }

  public synchronized boolean updateContainer(VeilGeckoContainer updated) {
    if (updated == null) return false;
    for (int i = 0; i < containers.size(); i++) {
      if (containers.get(i).id.equals(updated.id)) {
        containers.set(i, updated);
        return true;
      }
    }
    return false;
  }

  public synchronized boolean deleteContainer(String id) {
    if (id == null || VeilGeckoContainer.DEFAULT_ID.equals(id)) {
      return false;
    }
    for (int i = 0; i < containers.size(); i++) {
      if (containers.get(i).id.equals(id)) {
        containers.remove(i);
        return true;
      }
    }
    return false;
  }

  public synchronized JSONObject buildProxyRouterPayload(
      String activeContextId, String expectedContextId) throws JSONException {
    return buildProxyRouterPayload(activeContextId, expectedContextId, null);
  }

  public synchronized JSONObject buildProxyRouterPayload(
      String activeContextId,
      String expectedContextId,
      Map<String, Integer> mihomoContainerPorts)
      throws JSONException {
    JSONObject payload = new JSONObject();
    payload.put("type", "syncRoutes");
    if (activeContextId != null && !activeContextId.isEmpty()) {
      payload.put("activeContextId", activeContextId);
    }
    if (expectedContextId != null && !expectedContextId.isEmpty()) {
      payload.put("expectedContextId", expectedContextId);
    }

    JSONObject proxies = new JSONObject();
    JSONObject aliases = new JSONObject();
    for (VeilGeckoContainer c : containers) {
      String ctxId = c.getContextId();
      String safeCtxId = c.getSafeContextId();
      JSONObject spec = c.toProxyRouterSpec(mihomoContainerPorts);
      proxies.put(ctxId, spec);
      if (safeCtxId != null) {
        proxies.put(safeCtxId, spec);
        aliases.put(safeCtxId, ctxId);
      }
      aliases.put(ctxId, ctxId);
    }
    payload.put("containerProxies", proxies);
    payload.put("contextAliases", aliases);
    return payload;
  }

  public synchronized String toJsonString() throws JSONException {
    JSONObject root = new JSONObject();
    root.put("version", 1);
    root.put("nextSeq", nextSeq);
    JSONArray arr = new JSONArray();
    for (VeilGeckoContainer c : containers) {
      arr.put(c.toJson());
    }
    root.put("containers", arr);
    return root.toString(2);
  }

  public synchronized void fromJsonString(String raw) throws JSONException {
    containers.clear();
    nextSeq = 1;
    if (raw != null && !raw.trim().isEmpty()) {
      JSONObject root = new JSONObject(raw);
      nextSeq = Math.max(1, root.optInt("nextSeq", 1));
      JSONArray arr = root.optJSONArray("containers");
      if (arr != null) {
        for (int i = 0; i < arr.length(); i++) {
          JSONObject item = arr.optJSONObject(i);
          if (item != null) {
            VeilGeckoContainer c = VeilGeckoContainer.fromJson(item);
            if (findById(c.id) == null) {
              containers.add(c);
            }
          }
        }
      }
    }
    ensureDefaultContainer();
  }

  public synchronized void loadFromFile(File file) {
    if (file == null || !file.exists()) {
      ensureDefaultContainer();
      return;
    }
    try (FileInputStream fis = new FileInputStream(file)) {
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = fis.read(buf)) != -1) {
        bos.write(buf, 0, n);
      }
      fromJsonString(bos.toString(StandardCharsets.UTF_8.name()));
    } catch (Exception e) {
      containers.clear();
      ensureDefaultContainer();
    }
  }

  public synchronized void saveToFile(File file) throws IOException {
    if (file == null) return;
    File parent = file.getParentFile();
    if (parent != null && !parent.exists()) {
      parent.mkdirs();
    }
    try (FileOutputStream fos = new FileOutputStream(file)) {
      fos.write(toJsonString().getBytes(StandardCharsets.UTF_8));
    } catch (JSONException e) {
      throw new IOException("Failed to serialize containers", e);
    }
  }
}

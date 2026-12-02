package com.ziro.veil.gecko;

import android.content.Context;
import android.util.Log;
import com.acid.browser.AcidIo;
import com.acid.browser.AcidLocale;
import com.acid.browser.BrowserDataStore;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight 127.0.0.1 loopback HTTP server hosting Veil Gecko's interactive homepage
 * ({@code /home}) and live JSON state ({@code /api/state}) with zero cross-origin or WebView hacks.
 */
public final class VeilHomeServer {
  private static final String TAG = "VeilHomeServer";

  private final Context appContext;
  private final VeilGeckoContainerStore containerStore;
  private final VeilHomeShortcutStore shortcutStore;
  private final BrowserDataStore dataStore;
  private final ExecutorService executor = Executors.newCachedThreadPool();

  private ServerSocket serverSocket;
  private volatile int port = 0;
  private volatile boolean running = false;
  private volatile String cachedHomeHtml;
  private volatile String activeContainerId = VeilGeckoContainer.DEFAULT_ID;

  public VeilHomeServer(
      Context context,
      VeilGeckoContainerStore containerStore,
      VeilHomeShortcutStore shortcutStore,
      BrowserDataStore dataStore) {
    this.appContext = context.getApplicationContext();
    this.containerStore = containerStore;
    this.shortcutStore = shortcutStore;
    this.dataStore = dataStore;
  }

  public synchronized void start() {
    if (running && port > 0) return;
    try {
      InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
      serverSocket = new ServerSocket(0, 16, loopback);
      port = serverSocket.getLocalPort();
      running = true;
      Thread acceptThread = new Thread(this::acceptLoop, "VeilHomeServer");
      acceptThread.setDaemon(true);
      acceptThread.start();
    } catch (IOException e) {
      Log.e(TAG, "Failed to start VeilHomeServer", e);
      port = 0;
      running = false;
    }
  }

  public synchronized void stop() {
    running = false;
    if (serverSocket != null) {
      try {
        serverSocket.close();
      } catch (IOException ignored) {
      }
      serverSocket = null;
    }
    port = 0;
  }

  public void setActiveContainerId(String containerId) {
    if (containerId != null && !containerId.isEmpty()) {
      this.activeContainerId = containerId;
    }
  }

  public String getBaseUrl() {
    return port > 0 ? ("http://127.0.0.1:" + port) : "";
  }

  public String getHomeUrl() {
    return port > 0 ? ("http://127.0.0.1:" + port + "/home") : VeilGeckoUrlUtils.HOME_ASSET_URL;
  }

  private void acceptLoop() {
    while (running && serverSocket != null && !serverSocket.isClosed()) {
      try {
        Socket sock = serverSocket.accept();
        executor.execute(() -> handleSocket(sock));
      } catch (IOException e) {
        if (running) {
          Log.w(TAG, "HomeServer accept error", e);
        }
      }
    }
  }

  private void handleSocket(Socket sock) {
    try (Socket s = sock;
        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream()) {
      s.setSoTimeout(3000);
      String requestLine = readLine(in);
      if (requestLine == null || requestLine.isEmpty()) return;
      // Drain headers
      String line;
      while ((line = readLine(in)) != null && !line.isEmpty()) {
        // ignore
      }
      String[] parts = requestLine.split(" ");
      String path = parts.length >= 2 ? parts[1] : "/home";
      int q = path.indexOf('?');
      if (q >= 0) path = path.substring(0, q);

      if ("/api/state".equals(path)) {
        byte[] json = buildStateJson().getBytes(StandardCharsets.UTF_8);
        writeResponse(out, "200 OK", "application/json; charset=utf-8", json);
      } else {
        byte[] html = loadHomeHtml().getBytes(StandardCharsets.UTF_8);
        writeResponse(out, "200 OK", "text/html; charset=utf-8", html);
      }
    } catch (Exception ignored) {
    }
  }

  private String loadHomeHtml() {
    if (cachedHomeHtml != null) return cachedHomeHtml;
    String html = AcidIo.readAssetUtf8OrEmpty(appContext, "home.html");
    if (html != null && !html.isEmpty()) {
      cachedHomeHtml = html;
      return html;
    }
    return "<!doctype html><html><body><h2>Veil Gecko</h2></body></html>";
  }

  private String buildStateJson() {
    try {
      JSONObject root = new JSONObject();
      root.put("dark", dataStore != null && dataStore.isDarkMode());
      root.put("lang", AcidLocale.isEnglish() ? "en" : "zh");
      root.put("activeContainerId", activeContainerId);

      // Containers map
      JSONObject containersObj = new JSONObject();
      for (VeilGeckoContainer c : containerStore.getAll()) {
        JSONObject co = new JSONObject();
        co.put("id", c.id);
        co.put("name", c.name);
        co.put("color", String.format(Locale.US, "#%06X", (0xFFFFFF & c.color)));
        co.put("proxy", c.getMaskedProxyLabel());
        containersObj.put(c.id, co);
      }
      root.put("containers", containersObj);

      // Shortcuts
      JSONArray scArr = new JSONArray();
      for (VeilHomeShortcutStore.Shortcut s : shortcutStore.getAll()) {
        JSONObject so = new JSONObject();
        so.put("id", s.id);
        so.put("title", s.title);
        so.put("url", s.url);
        so.put("containerId", s.containerId);
        so.put("color", String.format(Locale.US, "#%06X", (0xFFFFFF & s.accentColor)));
        VeilGeckoContainer bound = containerStore.findById(s.containerId);
        if (bound != null && !bound.isDefault()) {
          so.put("containerName", bound.name);
          so.put("containerColor", String.format(Locale.US, "#%06X", (0xFFFFFF & bound.color)));
        }
        scArr.put(so);
      }
      root.put("shortcuts", scArr);

      // Recent bookmarks (up to 12)
      JSONArray bmArr = new JSONArray();
      if (dataStore != null) {
        List<BrowserDataStore.EntryItem> bms = dataStore.loadBookmarks();
        int maxBm = Math.min(12, bms.size());
        for (int i = 0; i < maxBm; i++) {
          BrowserDataStore.EntryItem bm = bms.get(i);
          if (bm == null || bm.url.isEmpty()) continue;
          JSONObject bo = new JSONObject();
          bo.put("title", bm.title.isEmpty() ? bm.url : bm.title);
          bo.put("url", bm.url);
          String cid = VeilGeckoContainer.sanitizeId(bm.containerId);
          bo.put("containerId", cid);
          VeilGeckoContainer bound = containerStore.findById(cid);
          if (bound != null && !bound.isDefault()) {
            bo.put("containerName", bound.name);
            bo.put("containerColor", String.format(Locale.US, "#%06X", (0xFFFFFF & bound.color)));
          }
          bmArr.put(bo);
        }
      }
      root.put("bookmarks", bmArr);

      // Recent history (up to 8, deduplicated by host/url)
      JSONArray histArr = new JSONArray();
      if (dataStore != null) {
        List<BrowserDataStore.EntryItem> hist = dataStore.loadHistory();
        int maxH = Math.min(8, hist.size());
        for (int i = 0; i < maxH; i++) {
          BrowserDataStore.EntryItem h = hist.get(i);
          if (h == null || h.url.isEmpty()) continue;
          JSONObject ho = new JSONObject();
          ho.put("title", h.title.isEmpty() ? VeilGeckoHostHelper.extractRawHost(h.url) : h.title);
          ho.put("url", h.url);
          String cid = VeilGeckoContainer.sanitizeId(h.containerId);
          ho.put("containerId", cid);
          VeilGeckoContainer bound = containerStore.findById(cid);
          if (bound != null && !bound.isDefault()) {
            ho.put("containerName", bound.name);
            ho.put("containerColor", String.format(Locale.US, "#%06X", (0xFFFFFF & bound.color)));
          }
          histArr.put(ho);
        }
      }
      root.put("recent", histArr);

      return root.toString();
    } catch (Exception e) {
      return "{}";
    }
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') break;
      if (b != '\r') bos.write(b);
      if (bos.size() > 4096) break;
    }
    if (b == -1 && bos.size() == 0) return null;
    return bos.toString(StandardCharsets.UTF_8.name());
  }

  private static void writeResponse(OutputStream out, String status, String contentType, byte[] body)
      throws IOException {
    String headers =
        "HTTP/1.1 " + status + "\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
    out.write(headers.getBytes(StandardCharsets.US_ASCII));
    out.write(body);
    out.flush();
  }
}

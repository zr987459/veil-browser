package com.ziro.veil.gecko;

import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.acid.browser.AcidAsync;
import com.acid.browser.AcidLocale;
import com.acid.browser.BrowserDataStore;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilNodeProbeManager;
import com.acid.browser.VeilProxySubscriptionManager;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.WebExtension;

/**
 * Process-wide singleton managing GeckoRuntime, container persistence,
 * BrowserDataStore (bookmarks/history/settings), Mihomo multi-container parallel engine,
 * proxy subscriptions, node probe manager, and the built-in veil-proxy-router WebExtension.
 */
public final class VeilGeckoRuntime {
  private static final String TAG = "VeilGeckoRuntime";
  public static final String PROXY_ROUTER_ID = "veil-proxy-router@ziro.veil";
  public static final String PROXY_ROUTER_URI = "resource://android/assets/extensions/veil-proxy-router/";
  public static final String NATIVE_APP_PROXY = "veilProxyRouter";

  private static VeilGeckoRuntime instance;

  private final Context appContext;
  private final GeckoRuntime runtime;
  private final VeilGeckoContainerStore containerStore;
  private final File storeFile;
  private final BrowserDataStore dataStore;
  private final VeilProxySubscriptionManager subscriptionManager;
  private final VeilMihomoEngine mihomoEngine;
  private final VeilNodeProbeManager nodeProbeManager;
  private final VeilHomeShortcutStore homeShortcutStore;
  private final VeilHomeServer homeServer;

  private WebExtension.Port proxyPort;
  private String activeContextId = "veil_default";
  private String expectedContextId = null;
  private volatile Map<String, Integer> activeMihomoPorts = Collections.emptyMap();

  private VeilGeckoRuntime(@NonNull Context context) {
    this.appContext = context.getApplicationContext();
    this.storeFile = new File(appContext.getFilesDir(), VeilGeckoContainerStore.STORE_FILENAME);
    this.containerStore = new VeilGeckoContainerStore();
    this.containerStore.loadFromFile(storeFile);

    this.dataStore = new BrowserDataStore(appContext);
    AcidLocale.syncFromDataStore(appContext, dataStore);

    this.subscriptionManager = new VeilProxySubscriptionManager(appContext);
    this.mihomoEngine = new VeilMihomoEngine(appContext);
    this.nodeProbeManager = new VeilNodeProbeManager(subscriptionManager, mihomoEngine);
    this.homeShortcutStore = new VeilHomeShortcutStore(appContext);
    this.homeServer = new VeilHomeServer(appContext, containerStore, homeShortcutStore, dataStore);
    this.homeServer.start();

    ContentBlocking.Settings cbSettings =
        new ContentBlocking.Settings.Builder()
            .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.DEFAULT)
            .antiTracking(ContentBlocking.AntiTracking.DEFAULT)
            .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            .build();

    GeckoRuntimeSettings runtimeSettings =
        new GeckoRuntimeSettings.Builder()
            .consoleOutput(true)
            .extensionsProcessEnabled(true)
            .extensionsWebAPIEnabled(true)
            .remoteDebuggingEnabled(dataStore.isWebDebuggingEnabled())
            .contentBlocking(cbSettings)
            .build();

    this.runtime = GeckoRuntime.create(appContext, runtimeSettings);
    applyEngineSettings();
    installBuiltInProxyRouter();
    syncProxyRoutesAsync();
  }

  public void applyEngineSettings() {
    if (runtime == null || dataStore == null) return;
    GeckoRuntimeSettings settings = runtime.getSettings();
    settings.setRemoteDebuggingEnabled(dataStore.isWebDebuggingEnabled());
    ContentBlocking.Settings cb = settings.getContentBlocking();
    if (cb != null) {
      cb.setEnhancedTrackingProtectionLevel(
          dataStore.isAdBlockEnabled()
              ? ContentBlocking.EtpLevel.STRICT
              : ContentBlocking.EtpLevel.NONE);
    }
  }

  public int getLocalProxyPortForContainer(@Nullable String containerId) {
    if (containerId == null) return 0;
    Integer port = activeMihomoPorts.get(containerId);
    if (port != null && port > 0) return port;
    VeilGeckoContainer c = containerStore.findById(containerId);
    if (c != null && !c.isMihomoNodeBound() && c.hasActiveProxy()) {
      return c.proxyPort;
    }
    return 0;
  }

  public static synchronized VeilGeckoRuntime getInstance(@NonNull Context context) {
    if (instance == null) {
      instance = new VeilGeckoRuntime(context);
    }
    return instance;
  }

  public GeckoRuntime getRuntime() {
    return runtime;
  }

  public VeilGeckoContainerStore getContainerStore() {
    return containerStore;
  }

  public BrowserDataStore getDataStore() {
    return dataStore;
  }

  public VeilProxySubscriptionManager getSubscriptionManager() {
    return subscriptionManager;
  }

  public VeilMihomoEngine getMihomoEngine() {
    return mihomoEngine;
  }

  public VeilNodeProbeManager getNodeProbeManager() {
    return nodeProbeManager;
  }

  public VeilHomeShortcutStore getHomeShortcutStore() {
    return homeShortcutStore;
  }

  public VeilHomeServer getHomeServer() {
    return homeServer;
  }

  public Map<String, Integer> getActiveMihomoPorts() {
    return activeMihomoPorts;
  }

  public void saveContainers() {
    try {
      containerStore.saveToFile(storeFile);
    } catch (IOException e) {
      Log.e(TAG, "Failed to save containers", e);
    }
    syncProxyRoutesAsync();
  }

  public void setActiveContextId(@Nullable String contextId) {
    if (contextId != null && !contextId.isEmpty()) {
      this.activeContextId = contextId;
      if (contextId.startsWith("veil_")) {
        homeServer.setActiveContainerId(contextId.substring("veil_".length()));
      }
      pushRouterPayload();
    }
  }

  public void expectNextSessionContext(@Nullable String contextId) {
    this.expectedContextId = contextId;
    if (proxyPort != null && contextId != null && !contextId.isEmpty()) {
      try {
        JSONObject msg = new JSONObject();
        msg.put("type", "expectSession");
        msg.put("contextId", contextId);
        proxyPort.postMessage(msg);
      } catch (Exception e) {
        Log.w(TAG, "Failed to post expectSession", e);
      }
    }
  }

  public void syncProxyRoutes() {
    syncProxyRoutesAsync();
  }

  public void syncProxyRoutesAsync() {
    AcidAsync.runSerialized(
        () -> {
          Map<String, VeilProxySubscriptionManager.ProxyNode> mihomoBindings =
              new LinkedHashMap<>();
          for (VeilGeckoContainer c : containerStore.getAll()) {
            if (c.isMihomoNodeBound() && c.proxyUri != null && !c.proxyUri.isEmpty()) {
              String nodeId = VeilProxySubscriptionManager.extractNodeId(c.proxyUri);
              VeilProxySubscriptionManager.ProxyNode node =
                  nodeId != null && !nodeId.isEmpty() ? subscriptionManager.getNode(nodeId) : null;
              if (node != null && !node.isDirectTunnelSupported()) {
                mihomoBindings.put(c.id, node);
              }
            }
          }
          try {
            if (mihomoBindings.isEmpty()) {
              mihomoEngine.stopMultiContainerRouting();
              activeMihomoPorts = Collections.emptyMap();
            } else {
              activeMihomoPorts = mihomoEngine.startMultiContainerRouting(mihomoBindings);
            }
          } catch (Throwable t) {
            Log.e(TAG, "Failed starting multi-container Mihomo routing", t);
          }
          pushRouterPayload();
        });
  }

  private void pushRouterPayload() {
    if (proxyPort == null) return;
    try {
      JSONObject payload =
          containerStore.buildProxyRouterPayload(
              activeContextId, expectedContextId, activeMihomoPorts);
      proxyPort.postMessage(payload);
    } catch (JSONException e) {
      Log.e(TAG, "Failed to build proxy payload", e);
    }
  }

  private void installBuiltInProxyRouter() {
    runtime
        .getWebExtensionController()
        .ensureBuiltIn(PROXY_ROUTER_URI, PROXY_ROUTER_ID)
        .accept(
            ext -> {
              if (ext == null) return;
              ext.setMessageDelegate(
                  new WebExtension.MessageDelegate() {
                    @Override
                    @Nullable
                    public GeckoResult<Object> onMessage(
                        @NonNull String nativeApp,
                        @NonNull Object message,
                        @NonNull WebExtension.MessageSender sender) {
                      return null;
                    }

                    @Override
                    public void onConnect(@NonNull WebExtension.Port port) {
                      proxyPort = port;
                      port.setDelegate(
                          new WebExtension.PortDelegate() {
                            @Override
                            public void onPortMessage(
                                @NonNull Object message, @NonNull WebExtension.Port p) {
                              pushRouterPayload();
                            }

                            @Override
                            public void onDisconnect(@NonNull WebExtension.Port p) {
                              if (proxyPort == p) {
                                proxyPort = null;
                              }
                            }
                          });
                      pushRouterPayload();
                    }
                  },
                  NATIVE_APP_PROXY);
            },
            err -> Log.e(TAG, "Failed to install built-in proxy router", err));
  }
}

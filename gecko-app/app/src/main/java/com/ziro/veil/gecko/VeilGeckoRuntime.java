package com.ziro.veil.gecko;

import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;
import org.mozilla.geckoview.ContentBlocking;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.WebExtension;

/**
 * Process-wide singleton managing GeckoRuntime, container persistence, and
 * the built-in veil-proxy-router WebExtension native port.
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

  private WebExtension.Port proxyPort;
  private String activeContextId = "veil_default";
  private String expectedContextId = null;

  private VeilGeckoRuntime(@NonNull Context context) {
    this.appContext = context.getApplicationContext();
    this.storeFile = new File(appContext.getFilesDir(), VeilGeckoContainerStore.STORE_FILENAME);
    this.containerStore = new VeilGeckoContainerStore();
    this.containerStore.loadFromFile(storeFile);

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
            .contentBlocking(cbSettings)
            .build();

    this.runtime = GeckoRuntime.create(appContext, runtimeSettings);
    installBuiltInProxyRouter();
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

  public void saveContainers() {
    try {
      containerStore.saveToFile(storeFile);
    } catch (IOException e) {
      Log.e(TAG, "Failed to save containers", e);
    }
    syncProxyRoutes();
  }

  public void setActiveContextId(@Nullable String contextId) {
    if (contextId != null && !contextId.isEmpty()) {
      this.activeContextId = contextId;
      syncProxyRoutes();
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
    if (proxyPort == null) return;
    try {
      JSONObject payload =
          containerStore.buildProxyRouterPayload(activeContextId, expectedContextId);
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
                              syncProxyRoutes();
                            }

                            @Override
                            public void onDisconnect(@NonNull WebExtension.Port p) {
                              if (proxyPort == p) {
                                proxyPort = null;
                              }
                            }
                          });
                      syncProxyRoutes();
                    }
                  },
                  NATIVE_APP_PROXY);
            },
            err -> Log.e(TAG, "Failed to install built-in proxy router", err));
  }
}

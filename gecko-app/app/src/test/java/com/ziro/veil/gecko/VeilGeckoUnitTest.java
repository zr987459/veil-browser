package com.ziro.veil.gecko;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class VeilGeckoUnitTest {
  @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void containerCrudAndPersistenceRoundTrip() throws Exception {
    VeilGeckoContainerStore store = new VeilGeckoContainerStore();
    assertEquals(1, store.getAll().size());
    assertNotNull(store.findById(VeilGeckoContainer.DEFAULT_ID));

    VeilGeckoContainer c1 = store.createContainer("美区 Google", VeilGeckoContainer.PALETTE[1]);
    c1.applyProxyUrl("socks5://user1:secretPass@127.0.0.1:1080");
    c1.desktopMode = true;
    assertTrue(store.updateContainer(c1));

    VeilGeckoContainer c2 = store.createContainer("工作区", VeilGeckoContainer.PALETTE[2]);
    assertEquals(3, store.getAll().size());
    assertFalse(store.deleteContainer(VeilGeckoContainer.DEFAULT_ID));
    assertTrue(store.deleteContainer(c2.id));
    assertEquals(2, store.getAll().size());

    File file = new File(tempFolder.getRoot(), "containers.json");
    store.saveToFile(file);

    VeilGeckoContainerStore reloaded = new VeilGeckoContainerStore();
    reloaded.loadFromFile(file);
    assertEquals(2, reloaded.getAll().size());

    VeilGeckoContainer loadedC1 = reloaded.findById(c1.id);
    assertNotNull(loadedC1);
    assertEquals("美区 Google", loadedC1.name);
    assertEquals("veil_" + c1.id, loadedC1.getContextId());
    assertTrue(loadedC1.getSafeContextId().startsWith("gvctx"));
    assertEquals(VeilGeckoContainer.PROXY_SOCKS5, loadedC1.proxyType);
    assertEquals("127.0.0.1", loadedC1.proxyHost);
    assertEquals(1080, loadedC1.proxyPort);
    assertEquals("user1", loadedC1.proxyUser);
    assertEquals("secretPass", loadedC1.proxyPass);
    assertTrue(loadedC1.desktopMode);
  }

  @Test
  public void amoUrlParsingAndSmartUrlResolution() {
    assertEquals(
        "immersive-translate",
        VeilGeckoUrlUtils.extractAmoSlug(
            "https://addons.mozilla.org/zh-CN/firefox/addon/immersive-translate/"));
    assertEquals(
        "ublock-origin",
        VeilGeckoUrlUtils.extractAmoSlug(
            "https://addons.mozilla.org/en-US/firefox/addon/ublock-origin/?utm_source=test"));
    assertEquals(
        "tampermonkey",
        VeilGeckoUrlUtils.extractAmoSlug(
            "https://addons.mozilla.org/firefox/addon/tampermonkey"));
    assertNull(
        VeilGeckoUrlUtils.extractAmoSlug("https://addons.mozilla.org/zh-CN/firefox/extensions/"));
    assertEquals(
        "https://addons.mozilla.org/firefox/downloads/latest/immersive-translate/latest.xpi",
        VeilGeckoUrlUtils.buildAmoLatestXpiUrl("immersive-translate"));

    assertEquals(VeilGeckoUrlUtils.HOME_ASSET_URL, VeilGeckoUrlUtils.resolveInputToUrl("   "));
    assertEquals(
        "https://accounts.google.com",
        VeilGeckoUrlUtils.resolveInputToUrl("https://accounts.google.com"));
    assertEquals("https://github.com", VeilGeckoUrlUtils.resolveInputToUrl("github.com"));
    assertEquals(
        "http://127.0.0.1:8080/test",
        VeilGeckoUrlUtils.resolveInputToUrl("127.0.0.1:8080/test"));
    assertEquals(
        "https://www.google.com/search?q=geckoview+webextension",
        VeilGeckoUrlUtils.resolveInputToUrl("geckoview webextension"));
  }

  @Test
  public void proxyParsingMaskingAndRouterPayload() throws Exception {
    VeilGeckoContainerStore store = new VeilGeckoContainerStore();
    VeilGeckoContainer httpContainer = store.createContainer("HTTP节点", VeilGeckoContainer.PALETTE[3]);
    httpContainer.applyProxyUrl("http://alice:topSecret99@proxy.example.com:8080");

    assertEquals("http://proxy.example.com:8080", httpContainer.getMaskedProxyLabel());
    assertFalse(httpContainer.getMaskedProxyLabel().contains("topSecret99"));
    assertFalse(httpContainer.getMaskedProxyLabel().contains("alice"));

    VeilGeckoContainer socksContainer =
        store.createContainer("SOCKS节点", VeilGeckoContainer.PALETTE[4]);
    socksContainer.applyProxyUrl("socks5://10.0.0.2:10808");
    assertEquals("socks5://10.0.0.2:10808", socksContainer.getMaskedProxyLabel());

    JSONObject payload =
        store.buildProxyRouterPayload(httpContainer.getContextId(), socksContainer.getContextId());
    assertEquals("syncRoutes", payload.getString("type"));
    assertEquals(httpContainer.getContextId(), payload.getString("activeContextId"));
    assertEquals(socksContainer.getContextId(), payload.getString("expectedContextId"));

    JSONObject proxies = payload.getJSONObject("containerProxies");
    JSONObject httpSpec = proxies.getJSONObject(httpContainer.getContextId());
    assertEquals("http", httpSpec.getString("type"));
    assertEquals("proxy.example.com", httpSpec.getString("host"));
    assertEquals(8080, httpSpec.getInt("port"));
    assertEquals("alice", httpSpec.getString("username"));
    assertEquals("topSecret99", httpSpec.getString("password"));

    JSONObject safeSocksSpec = proxies.getJSONObject(socksContainer.getSafeContextId());
    assertEquals("socks", safeSocksSpec.getString("type"));
    assertEquals("10.0.0.2", safeSocksSpec.getString("host"));
    assertEquals(10808, safeSocksSpec.getInt("port"));
    assertTrue(safeSocksSpec.getBoolean("proxyDNS"));
  }
}

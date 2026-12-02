package com.ziro.veil.gecko;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.acid.browser.BrowserDataStore;
import com.acid.browser.NetscapeBookmarkCodec;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilProxySubscriptionManager;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    c1.addKnownSiteHost("google.com");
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
    assertTrue(loadedC1.hasKnownSiteHost("google.com"));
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
    assertEquals(
        "accounts.google.com",
        VeilGeckoUrlUtils.extractDisplayHost("https://accounts.google.com/ServiceLogin"));
  }

  @Test
  public void proxyParsingMaskingAndRouterPayloadWithMihomo() throws Exception {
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

    VeilGeckoContainer mihomoContainer =
        store.createContainer("VLESS容器", VeilGeckoContainer.PALETTE[5]);
    List<VeilProxySubscriptionManager.ProxyNode> parsedNodes =
        VeilProxySubscriptionManager.parseSubscriptionContent(
            "sub0",
            "vless://11111111-1111-1111-1111-111111111111@edge.example.com:443?security=tls&type=ws#US-Node");
    assertEquals(1, parsedNodes.size());
    mihomoContainer.bindSubscriptionNode(parsedNodes.get(0));
    assertTrue(mihomoContainer.isMihomoNodeBound());
    assertTrue(mihomoContainer.hasActiveProxy());
    assertEquals("US-Node", mihomoContainer.getMaskedProxyLabel());

    Map<String, Integer> mihomoPorts = new LinkedHashMap<>();
    mihomoPorts.put(mihomoContainer.id, 28101);

    JSONObject payload =
        store.buildProxyRouterPayload(
            httpContainer.getContextId(), socksContainer.getContextId(), mihomoPorts);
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

    JSONObject mihomoSpec = proxies.getJSONObject(mihomoContainer.getContextId());
    assertEquals("http", mihomoSpec.getString("type"));
    assertEquals("127.0.0.1", mihomoSpec.getString("host"));
    assertEquals(28101, mihomoSpec.getInt("port"));
  }

  @Test
  public void hostHelperSameSiteFilterAndCapsuleSwitchPlan() {
    assertEquals("google.com", VeilGeckoHostHelper.extractRegistrableHost("https://accounts.google.com/v3"));
    assertEquals("bbc.co.uk", VeilGeckoHostHelper.extractRegistrableHost("https://news.bbc.co.uk/world"));
    assertEquals("tsinghua.edu.cn", VeilGeckoHostHelper.extractRegistrableHost("https://www.tsinghua.edu.cn"));

    VeilGeckoContainer def = new VeilGeckoContainer(VeilGeckoContainer.DEFAULT_ID, "默认", VeilGeckoContainer.PALETTE[0]);
    VeilGeckoContainer cUs = new VeilGeckoContainer("us", "美区", VeilGeckoContainer.PALETTE[1]);
    VeilGeckoContainer cWork = new VeilGeckoContainer("work", "工作", VeilGeckoContainer.PALETTE[2]);
    cUs.addKnownSiteHost("google.com");

    List<VeilGeckoContainer> all = Arrays.asList(def, cUs, cWork);

    // Home page shows all containers
    List<VeilGeckoContainer> homeList =
        VeilGeckoHostHelper.resolveVisibleStripContainers(
            all,
            Collections.emptyList(),
            def.id,
            "http://127.0.0.1:18888/",
            "http://127.0.0.1:18888/",
            Collections.emptyList(),
            Collections.emptyList());
    assertEquals(3, homeList.size());

    // Real google.com page hides unrelated cWork, keeps active def + matching cUs
    List<VeilGeckoContainer> googleList =
        VeilGeckoHostHelper.resolveVisibleStripContainers(
            all,
            Collections.emptyList(),
            def.id,
            "https://mail.google.com/mail/u/0/",
            "http://127.0.0.1:18888/",
            Collections.emptyList(),
            Collections.emptyList());
    assertEquals(2, googleList.size());
    assertEquals(def.id, googleList.get(0).id);
    assertEquals(cUs.id, googleList.get(1).id);

    // Clicking active container -> ALREADY_ACTIVE
    VeilGeckoHostHelper.CapsuleSwitchPlan activePlan =
        VeilGeckoHostHelper.resolveContainerSwitchPlan(
            Collections.emptyList(),
            null,
            VeilGeckoContainer.DEFAULT_ID,
            "https://mail.google.com/",
            "http://127.0.0.1:18888/");
    assertEquals(VeilGeckoHostHelper.CapsuleSwitchPlan.Action.ALREADY_ACTIVE, activePlan.action);

    // Clicking cUs with no open tabs -> OPEN_NEW_HOME_TAB
    VeilGeckoHostHelper.CapsuleSwitchPlan openPlan =
        VeilGeckoHostHelper.resolveContainerSwitchPlan(
            Collections.emptyList(),
            null,
            cUs.id,
            "https://mail.google.com/",
            "http://127.0.0.1:18888/");
    assertEquals(VeilGeckoHostHelper.CapsuleSwitchPlan.Action.OPEN_NEW_HOME_TAB, openPlan.action);
  }

  @Test
  public void subscriptionParsingAndMultiContainerMihomoYaml() {
    String rawLinks =
        "vless://11111111-1111-1111-1111-111111111111@us1.example.com:443?security=tls&type=ws#US-WS\n"
            + "trojan://pass123@jp1.example.com:443?sni=jp1.example.com#JP-Trojan\n"
            + "hy2://auth@sg1.example.com:8443?sni=sg1.example.com#SG-HY2\n";
    String b64 = Base64.getEncoder().encodeToString(rawLinks.getBytes(StandardCharsets.UTF_8));

    List<VeilProxySubscriptionManager.ProxyNode> nodes =
        VeilProxySubscriptionManager.parseSubscriptionContent("sub1", b64);
    assertEquals(3, nodes.size());
    assertEquals("US-WS", nodes.get(0).name);
    assertEquals("JP-Trojan", nodes.get(1).name);
    assertEquals("SG-HY2", nodes.get(2).name);

    Map<String, VeilProxySubscriptionManager.ProxyNode> bindings = new LinkedHashMap<>();
    bindings.put("c1", nodes.get(0));
    bindings.put("c2", nodes.get(1));

    Map<String, Integer> ports = new LinkedHashMap<>();
    ports.put("c1", 28101);
    ports.put("c2", 28102);

    String yaml = VeilMihomoEngine.buildMultiContainerConfigYaml(bindings, ports);
    assertTrue(yaml.contains("listeners:"));
    assertTrue(yaml.contains("port: 28101"));
    assertTrue(yaml.contains("port: 28102"));
    assertTrue(yaml.contains("veil-listener-c1-0"));
    assertTrue(yaml.contains("veil-listener-c2-1"));
    assertTrue(yaml.contains("veil_c_c1_0"));
    assertTrue(yaml.contains("veil_c_c2_1"));
    assertTrue(yaml.contains("proxies:"));
  }

  @Test
  public void netscapeBookmarkRoundTripAndSafeUrlFilter() {
    String sampleHtml =
        "<!DOCTYPE NETSCAPE-Bookmark-file-1>\n"
            + "<DL><p>\n"
            + "  <DT><H3>AI Tools</H3>\n"
            + "  <DL><p>\n"
            + "    <DT><A HREF=\"https://chatgpt.com\">ChatGPT</A>\n"
            + "    <DT><A HREF=\"javascript:alert(1)\">BadXSS</A>\n"
            + "  </DL><p>\n"
            + "</DL><p>\n";

    NetscapeBookmarkCodec.ImportParseResult parsed =
        NetscapeBookmarkCodec.parseImportContent(sampleHtml);
    assertTrue(parsed.ok);
    assertEquals(1, parsed.items.size());
    BrowserDataStore.EntryItem item = parsed.items.get(0);
    assertEquals("ChatGPT", item.title);
    assertEquals("https://chatgpt.com", item.url);
    assertEquals("AI Tools", item.folder);

    String exported = NetscapeBookmarkCodec.exportToHtml(parsed.items);
    assertTrue(exported.contains("ChatGPT"));
    assertTrue(exported.contains("https://chatgpt.com"));
    assertTrue(exported.contains("AI Tools"));
    assertFalse(exported.contains("javascript:alert"));
  }
}

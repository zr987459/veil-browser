package com.ziro.veil.gecko;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.acid.browser.AcidFileProvider;
import com.acid.browser.AcidIcons;
import com.acid.browser.AcidLocale;
import com.acid.browser.AcidOverlay;
import com.acid.browser.AcidSandboxTools;
import com.acid.browser.AcidSettings;
import com.acid.browser.AgentAttachmentHelper;
import com.acid.browser.AgentOverlayView;
import com.acid.browser.BrowserActivity;
import com.acid.browser.BrowserController;
import com.acid.browser.BrowserDataStore;
import com.acid.browser.BrowserMenuSheet;
import com.acid.browser.BuildInfo;
import com.acid.browser.NetscapeBookmarkCodec;
import com.acid.browser.OverlayStackManager;
import com.acid.browser.TabBackNavigationPolicy;
import com.acid.browser.UserscriptManager;
import com.acid.browser.VeilContainerEnv;
import com.acid.browser.VeilContainerManager;
import com.acid.browser.VeilCookieManager;
import com.acid.browser.VeilKeepAliveManager;
import com.acid.browser.VeilKeepAliveService;
import com.acid.browser.VeilMcpRelayClient;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilNodeProbeManager;
import com.acid.browser.VeilPinchZoom;
import com.acid.browser.VeilProxyManager;
import com.acid.browser.VeilProxySubscriptionManager;
import com.acid.browser.VeilProxyTunnel;
import com.acid.browser.VeilSitePrivacyManager;
import com.acid.browser.WebAppShortcutManager;
import com.acid.browser.WebAutomationDriver;
import com.acid.browser.download.DownloadCoordinator;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class VeilGeckoUnitTest {

  @Test
  public void geckoContextIdMappingMatchesContainers() {
    assertEquals("veil_default", VeilGeckoRuntime.contextIdForContainer(null));
    assertEquals("veil_default", VeilGeckoRuntime.contextIdForContainer(""));
    assertEquals(
        "veil_default",
        VeilGeckoRuntime.contextIdForContainer(VeilContainerManager.DEFAULT_CONTAINER_ID));
    assertEquals("veil_default", VeilGeckoRuntime.contextIdForContainer("veil_default"));
    assertEquals("veil_us_work", VeilGeckoRuntime.contextIdForContainer("us_work"));
    assertEquals("veil_c3", VeilGeckoRuntime.contextIdForContainer("c3"));
    assertEquals("veil_c3", VeilGeckoRuntime.contextIdForContainer("veil_c3"));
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
  public void fullScopeCookieJsonNetscapeAndHeaderRoundTrip() {
    String jsonInput =
        "[{\"name\":\"SID\",\"value\":\"abc=123\",\"domain\":\".google.com\",\"path\":\"/\","
            + "\"secure\":true,\"httpOnly\":true,\"sameSite\":\"lax\",\"expirationDate\":1893456000}]";
    List<VeilCookieManager.CookieEntry> parsedJson =
        VeilCookieManager.parseImportedCookies(jsonInput, "google.com");
    assertEquals(1, parsedJson.size());
    VeilCookieManager.CookieEntry sid = parsedJson.get(0);
    assertEquals("SID", sid.name);
    assertEquals("abc=123", sid.value);
    assertEquals(".google.com", sid.domain);
    assertTrue(sid.secure);
    assertTrue(sid.httpOnly);
    assertEquals("lax", sid.sameSite);
    assertEquals(1893456000.0, sid.expirationDate, 0.5);

    String serialized = VeilCookieManager.formatCookieEditorJson(parsedJson, "google.com", true);
    List<VeilCookieManager.CookieEntry> roundTrip =
        VeilCookieManager.parseImportedCookies(serialized, "google.com");
    assertEquals(1, roundTrip.size());
    assertTrue(roundTrip.get(0).httpOnly);
    assertEquals("lax", roundTrip.get(0).sameSite);
    assertEquals(1893456000.0, roundTrip.get(0).expirationDate, 0.5);

    String netscapeInput =
        "# Netscape HTTP Cookie File\n"
            + "#HttpOnly_.github.com\tTRUE\t/\tTRUE\t1893456000\tuser_session\tsess_val\n"
            + ".github.com\tTRUE\t/\tTRUE\t0\tlogged_in\tyes\n";
    List<VeilCookieManager.CookieEntry> parsedNetscape =
        VeilCookieManager.parseImportedCookies(netscapeInput, "github.com");
    assertEquals(2, parsedNetscape.size());
    assertEquals("user_session", parsedNetscape.get(0).name);
    assertTrue(parsedNetscape.get(0).httpOnly);
    assertTrue(parsedNetscape.get(0).secure);
    assertEquals("logged_in", parsedNetscape.get(1).name);
    assertFalse(parsedNetscape.get(1).httpOnly);

    List<VeilCookieManager.CookieEntry> parsedHeader =
        VeilCookieManager.parseImportedCookies("foo=1; bar=hello=world", "example.com");
    assertEquals(2, parsedHeader.size());
    assertEquals("foo", parsedHeader.get(0).name);
    assertEquals("1", parsedHeader.get(0).value);
    assertEquals("example.com", parsedHeader.get(0).domain);
    assertEquals("foo=1; bar=hello=world", VeilCookieManager.formatCookieHeader(parsedHeader));
  }

  @Test
  public void proxyParsingMaskingAndMultiContainerMihomoYaml() {
    VeilProxyTunnel.ProxyEndpoint ep =
        VeilProxyTunnel.ProxyEndpoint.parse("socks5://alice:topSecret99@10.0.0.2:10808");
    assertNotNull(ep);
    assertTrue(ep.isSocks5());
    assertEquals("10.0.0.2", ep.host);
    assertEquals(10808, ep.port);
    assertEquals("alice", ep.username);
    assertEquals("topSecret99", ep.password);
    assertFalse(ep.toMaskedDisplay().contains("topSecret99"));
    assertFalse(ep.toMaskedDisplay().contains("alice"));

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
  public void backNavigationPolicyAndNetscapeBookmarkRoundTrip() {
    assertEquals(
        TabBackNavigationPolicy.Decision.WEBVIEW_GO_BACK,
        TabBackNavigationPolicy.resolve(true, true, 1, false, false));
    assertEquals(
        TabBackNavigationPolicy.Decision.EXIT_APP,
        TabBackNavigationPolicy.resolve(true, false, 1, true, false));
    assertEquals(
        TabBackNavigationPolicy.Decision.CLOSE_TAB,
        TabBackNavigationPolicy.resolve(true, false, 2, false, false));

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

  @Test
  public void proxyFailClosedSpecAndKeepAliveCookieBridge() {
    JSONObject failClosed = VeilGeckoRuntime.buildFailClosedSpec();
    assertEquals("failClosed", failClosed.optString("type"));
    JSONObject direct = VeilGeckoRuntime.buildDirectSpec();
    assertEquals("direct", direct.optString("type"));

    VeilCookieManager.CookieEntry parsed =
        VeilKeepAliveManager.parseSetCookieHeader(
            "SID=xyz123; Domain=.example.com; Path=/app; Secure; HttpOnly; SameSite=Lax; Max-Age=3600",
            "https://sub.example.com/app/home");
    assertNotNull(parsed);
    assertEquals("SID", parsed.name);
    assertEquals("xyz123", parsed.value);
    assertEquals(".example.com", parsed.domain);
    assertEquals("/app", parsed.path);
    assertTrue(parsed.secure);
    assertTrue(parsed.httpOnly);
    assertEquals("lax", parsed.sameSite);
    assertTrue(parsed.expirationDate > 0.0);

    VeilCookieManager.CookieEntry expired =
        new VeilCookieManager.CookieEntry("OLD", "1", ".example.com", "/", false, false, "", 1000.0);
    VeilCookieManager.CookieEntry wrongPath =
        new VeilCookieManager.CookieEntry("ADMIN", "2", ".example.com", "/admin", false, false, "", 0.0);
    VeilCookieManager.CookieEntry secureOnly =
        new VeilCookieManager.CookieEntry("SEC", "3", ".example.com", "/", true, true, "lax", 0.0);
    List<VeilCookieManager.CookieEntry> list = Arrays.asList(parsed, expired, wrongPath, secureOnly);

    String httpsHeader = VeilKeepAliveManager.buildCookieHeaderForUrl(list, "https://sub.example.com/app/home");
    assertTrue(httpsHeader.contains("SID=xyz123"));
    assertTrue(httpsHeader.contains("SEC=3"));
    assertFalse(httpsHeader.contains("OLD=1"));
    assertFalse(httpsHeader.contains("ADMIN=2"));

    String httpHeader = VeilKeepAliveManager.buildCookieHeaderForUrl(list, "http://sub.example.com/app/home");
    assertFalse(httpHeader.contains("SID=xyz123"));
    assertFalse(httpHeader.contains("SEC=3"));
  }

  @Test
  public void geckoShortcutUrlAndDownloadCookieCacheAndPermissions() {
    assertEquals(
        "https://x.com/home",
        WebAppShortcutManager.resolveShortcutUrl(true, "https://x.com/home", "file:///android_asset/homepage/index.html"));
    assertEquals(
        "https://github.com",
        WebAppShortcutManager.resolveShortcutUrl(false, "https://fallback.test", "https://github.com"));

    String dlUrl = "https://cdn.example.com/file.zip";
    DownloadCoordinator.cacheExternalCookieHeader(dlUrl, "token=abc");
    assertEquals("token=abc", DownloadCoordinator.resolveExternalCookieHeader(dlUrl));
    DownloadCoordinator.cacheExternalCookieHeader(dlUrl, null);
    assertNull(DownloadCoordinator.resolveExternalCookieHeader(dlUrl));

    assertEquals(
        VeilSitePrivacyManager.PERM_NOTIFICATIONS,
        VeilSitePrivacyManager.normalizePermissionType("notification"));
    assertEquals(
        VeilSitePrivacyManager.PERM_NOTIFICATIONS,
        VeilSitePrivacyManager.normalizePermissionType("notifications"));
  }

  @Test
  public void targetSdk35ManifestAndReceiverGuardsPresent() throws Exception {
    File manifest = resolveGeckoAppFile("src/main/AndroidManifest.xml");
    String manifestXml = new String(Files.readAllBytes(manifest.toPath()), StandardCharsets.UTF_8);
    assertTrue(
        "AndroidManifest.xml must declare FOREGROUND_SERVICE_DATA_SYNC",
        manifestXml.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"));
    assertTrue(
        "AndroidManifest.xml must declare POST_NOTIFICATIONS",
        manifestXml.contains("android.permission.POST_NOTIFICATIONS"));
    assertTrue(
        "VeilKeepAliveService must declare foregroundServiceType=\"dataSync\"",
        manifestXml.contains("android:foregroundServiceType=\"dataSync\""));

    File browserActivity = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String activitySrc =
        new String(Files.readAllBytes(browserActivity.toPath()), StandardCharsets.UTF_8);
    assertTrue(
        "BrowserActivity must specify Context.RECEIVER_EXPORTED on API 33+",
        activitySrc.contains("Context.RECEIVER_EXPORTED"));

    File keepAliveSvc =
        resolveGeckoAppFile("src/main/java/com/acid/browser/VeilKeepAliveService.java");
    String svcSrc = new String(Files.readAllBytes(keepAliveSvc.toPath()), StandardCharsets.UTF_8);
    assertTrue(
        "VeilKeepAliveService must pass FOREGROUND_SERVICE_TYPE_DATA_SYNC on API 29+",
        svcSrc.contains("FOREGROUND_SERVICE_TYPE_DATA_SYNC"));
  }

  @Test
  public void mihomoAndroidDnsAndControllerDelayConfigsAreValid() {
    List<VeilProxySubscriptionManager.ProxyNode> nodes =
        VeilProxySubscriptionManager.parseSubscriptionContent(
            "sub_dns",
            "vless://11111111-1111-1111-1111-111111111111@hk.example.com:443"
                + "?security=reality&pbk=pubkey123&sid=ab12&fp=chrome&sni=cdn.example.com&flow=xtls-rprx-vision#HK-Reality\n"
                + "trojan://secret@sg.example.com:443?sni=sg.example.com#SG-Trojan\n");
    assertEquals(2, nodes.size());

    String singleYaml = VeilMihomoEngine.buildSingleConfigYaml(nodes.get(0), 28101);
    String batchYaml = VeilMihomoEngine.buildBatchConfigYaml(nodes, Arrays.asList(28101, 28102));
    String delayYaml = VeilMihomoEngine.buildBatchDelayConfigYaml(nodes, 39123);

    Map<String, VeilProxySubscriptionManager.ProxyNode> multiNodes = new LinkedHashMap<>();
    multiNodes.put("c1", nodes.get(0));
    multiNodes.put("c2", nodes.get(1));
    Map<String, Integer> multiPorts = new LinkedHashMap<>();
    multiPorts.put("c1", 28101);
    multiPorts.put("c2", 28102);
    String multiYaml = VeilMihomoEngine.buildMultiContainerConfigYaml(multiNodes, multiPorts);

    for (String yaml : Arrays.asList(singleYaml, batchYaml, delayYaml, multiYaml)) {
      assertFalse("DNS must never be disabled on Android", yaml.contains("enable: false"));
      assertFalse("log-level must not be silent", yaml.contains("log-level: silent"));
      assertTrue(yaml.contains("log-level: warning"));
      assertTrue(yaml.contains("mode: rule"));
      assertTrue(yaml.contains("profile:\n  store-selected: false\n  store-fake-ip: false"));
      assertTrue(yaml.contains("ipv6: false"));
      assertTrue(yaml.contains("unified-delay: true"));
      assertTrue(yaml.contains("tcp-concurrent: true"));
      assertTrue(yaml.contains("dns:\n  enable: true"));
      assertTrue(yaml.contains("enhanced-mode: normal"));
      assertTrue(yaml.contains("default-nameserver:"));
      assertTrue(yaml.contains("proxy-server-nameserver:"));
      assertTrue(yaml.contains("nameserver:"));
      assertTrue(yaml.contains("223.5.5.5"));
      assertTrue(yaml.contains("119.29.29.29"));
      assertTrue(yaml.contains("180.76.76.76"));
      assertTrue(yaml.contains("8.8.8.8"));
      assertTrue(yaml.contains("1.1.1.1"));
      assertTrue(yaml.contains("rules:\n  - MATCH,DIRECT"));
      int dnsStart = yaml.indexOf("dns:\n");
      int dnsEnd = yaml.indexOf("proxies:\n");
      int listenersIdx = yaml.indexOf("listeners:\n");
      if (listenersIdx > dnsStart && listenersIdx < dnsEnd) dnsEnd = listenersIdx;
      int ctrlIdx = yaml.indexOf("external-controller:");
      if (ctrlIdx > dnsStart && ctrlIdx < dnsEnd) dnsEnd = ctrlIdx;
      String dnsSection = yaml.substring(dnsStart, dnsEnd);
      assertFalse("DNS block must not configure listen: port", dnsSection.contains("listen:"));
    }

    assertTrue(delayYaml.contains("external-controller: 127.0.0.1:39123"));
    assertFalse("Delay config must not allocate listeners", delayYaml.contains("listeners:"));
    assertTrue(delayYaml.contains("\"veil_n_0\""));
    assertTrue(delayYaml.contains("\"veil_n_1\""));
    assertEquals(8, VeilNodeProbeManager.LATENCY_CONCURRENCY);
    assertEquals(4_500, VeilNodeProbeManager.LATENCY_TIMEOUT_MS);
    assertEquals("http://cp.cloudflare.com/generate_204", VeilNodeProbeManager.URL_DELAY_TEST_204);
  }

  @Test
  public void clashYamlBlockAndFlowFidelityAndRewriteName() {
    String blockYaml =
        "---\r\n"
            + "port: 7890\r\n"
            + "proxies:\r\n"
            + "  - type: vless\r\n"
            + "    \"name\": \"🇭🇰 HK: 01, Fast\"\r\n"
            + "    server: hk.example.com # edge node\r\n"
            + "    port: 443\r\n"
            + "    uuid: 11111111-1111-1111-1111-111111111111\r\n"
            + "    udp: true\r\n"
            + "    tls: true\r\n"
            + "    alpn:\r\n"
            + "      - h2\r\n"
            + "      - http/1.1\r\n"
            + "    reality-opts:\r\n"
            + "      public-key: pub123\r\n"
            + "      short-id: ab12\r\n"
            + "    ws-opts:\r\n"
            + "      path: /ws?ed=2048\r\n"
            + "      headers:\r\n"
            + "        Host: cdn.example.com\r\n"
            + "        name: keep-nested-header\r\n"
            + "    smux:\r\n"
            + "      enabled: true\r\n"
            + "  - {name: \"🇺🇸 US: 01, \\\"VIP\\\" 'Bob's' 🇭🇰\", type: ss, server: us.example.com, port: 8388, cipher: aes-256-gcm, password: \"pw,1:2\", plugin: obfs, plugin-opts: {mode: websocket, host: obfs.example.com}}\r\n"
            + "  - {name: Bob's Node, type: trojan,\r\n"
            + "     server: jp.example.com, # comment\r\n"
            + "     port: 443, password: pass, grpc-opts: {grpc-service-name: mygrpc}}\r\n"
            + "proxy-groups:\r\n"
            + "  - name: PROXY\r\n"
            + "    type: select\r\n";

    List<VeilProxySubscriptionManager.ProxyNode> parsed =
        VeilProxySubscriptionManager.parseSubscriptionContent("sub_yaml", blockYaml);
    assertEquals(3, parsed.size());

    VeilProxySubscriptionManager.ProxyNode n0 = parsed.get(0);
    assertEquals("🇭🇰 HK: 01, Fast", n0.name);
    assertEquals("vless", n0.type);
    assertEquals("hk.example.com", n0.server);
    assertEquals(443, n0.port);
    String rewritten0 = VeilProxySubscriptionManager.rewriteClashYamlName(n0.clashYamlBlock, "veil_n_0");
    assertTrue(rewritten0.startsWith("name: \"veil_n_0\"\n"));
    assertFalse(rewritten0.contains("HK: 01, Fast"));
    assertTrue(rewritten0.contains("reality-opts:\n  public-key: pub123\n  short-id: ab12"));
    assertTrue(rewritten0.contains("ws-opts:\n  path: /ws?ed=2048"));
    assertTrue(rewritten0.contains("    name: keep-nested-header"));
    assertTrue(rewritten0.contains("smux:\n  enabled: true"));
    assertTrue(rewritten0.contains("alpn:\n  - h2"));

    VeilProxySubscriptionManager.ProxyNode n1 = parsed.get(1);
    assertEquals("ss", n1.type);
    assertEquals("us.example.com", n1.server);
    String rewritten1 = VeilProxySubscriptionManager.rewriteClashYamlName(n1.clashYamlBlock, "veil_n_1");
    assertTrue(rewritten1.startsWith("{name: \"veil_n_1\", "));
    assertTrue(rewritten1.contains("type: ss"));
    assertTrue(rewritten1.contains("password: \"pw,1:2\""));
    assertTrue(rewritten1.contains("plugin-opts: {mode: websocket, host: obfs.example.com}"));

    VeilProxySubscriptionManager.ProxyNode n2 = parsed.get(2);
    assertEquals("Bob's Node", n2.name);
    assertEquals("trojan", n2.type);
    assertEquals("jp.example.com", n2.server);
    String rewritten2 = VeilProxySubscriptionManager.rewriteClashYamlName(n2.clashYamlBlock, "veil_n_2");
    assertTrue(rewritten2.startsWith("{name: \"veil_n_2\", "));
    assertTrue(rewritten2.contains("grpc-opts: {grpc-service-name: mygrpc}"));
  }

  @Test
  public void uriParsersAndPlaceholderNodeFiltering() {
    String vmessJson =
        "{\"v\":\"2\",\"ps\":\"VMess-WS\",\"add\":\"vm.example.com\",\"port\":\"443\","
            + "\"id\":\"22222222-2222-2222-2222-222222222222\",\"aid\":\"0\",\"scy\":\"auto\","
            + "\"net\":\"ws\",\"host\":\"cdn.vm.example.com\",\"path\":\"/vmws\",\"tls\":\"tls\","
            + "\"sni\":\"sni.vm.example.com\",\"fp\":\"firefox\",\"allowInsecure\":1}";
    String vmessB64 = Base64.getEncoder().encodeToString(vmessJson.getBytes(StandardCharsets.UTF_8));
    String ssUserInfo =
        Base64.getEncoder().encodeToString("aes-256-gcm:sspass".getBytes(StandardCharsets.UTF_8));

    String content =
        "vless://11111111-1111-1111-1111-111111111111@vless-r.example.com:443"
            + "?security=reality&pbk=myPbk&sid=mySid&sni=www.microsoft.com&flow=xtls-rprx-vision"
            + "&type=grpc&serviceName=grpcSvc#VLESS-Reality\n"
            + "vmess://" + vmessB64 + "\n"
            + "trojan://tpass@tr.example.com:443?sni=tr.example.com&type=ws&path=/tr&host=h.tr.com&allowInsecure=1#Trojan-WS\n"
            + "ss://" + ssUserInfo + "@ss.example.com:8388?plugin=v2ray-plugin%3Bmode%3Dwebsocket%3Btls%3Bhost%3Dv2.example.com#SS-V2\n"
            + "hy2://hypass@hy.example.com:8443?obfs=salamander&obfs-password=opass&sni=hy.example.com&insecure=1#HY2-Node\n"
            + "tuic://33333333-3333-3333-3333-333333333333:tsecret@tuic.example.com:443?congestion_control=bbr&udp_relay_mode=native&alpn=h3&allow_insecure=1#TUIC-Node\n"
            + "vless://11111111-1111-1111-1111-111111111111@127.0.0.1:443#Fake-Loopback\n"
            + "trojan://fake@0.0.0.0:443#Fake-Zero\n"
            + "socks5://localhost:1080#Fake-Localhost\n"
            + "ss://" + ssUserInfo + "@[::1]:8388#Fake-V6\n";

    List<VeilProxySubscriptionManager.ProxyNode> nodes =
        VeilProxySubscriptionManager.parseSubscriptionContent("sub_uri", content);
    assertEquals("Placeholder nodes must be filtered", 6, nodes.size());

    VeilProxySubscriptionManager.ProxyNode vless = nodes.get(0);
    assertTrue(vless.clashYamlBlock.contains("udp: true"));
    assertTrue(vless.clashYamlBlock.contains("flow: \"xtls-rprx-vision\""));
    assertTrue(vless.clashYamlBlock.contains("client-fingerprint: \"chrome\""));
    assertTrue(vless.clashYamlBlock.contains("reality-opts:\n  public-key: \"myPbk\"\n  short-id: \"mySid\""));
    assertTrue(vless.clashYamlBlock.contains("network: grpc\ngrpc-opts:\n  grpc-service-name: \"grpcSvc\""));

    VeilProxySubscriptionManager.ProxyNode vmess = nodes.get(1);
    assertTrue(vmess.clashYamlBlock.contains("udp: true"));
    assertTrue(vmess.clashYamlBlock.contains("skip-cert-verify: true"));
    assertTrue(vmess.clashYamlBlock.contains("network: ws"));
    assertTrue(vmess.clashYamlBlock.contains("path: \"/vmws\""));

    VeilProxySubscriptionManager.ProxyNode trojan = nodes.get(2);
    assertTrue(trojan.clashYamlBlock.contains("udp: true"));
    assertTrue(trojan.clashYamlBlock.contains("skip-cert-verify: true"));
    assertTrue(trojan.clashYamlBlock.contains("Host: \"h.tr.com\""));

    VeilProxySubscriptionManager.ProxyNode ss = nodes.get(3);
    assertTrue(ss.clashYamlBlock.contains("udp: true"));
    assertTrue(ss.clashYamlBlock.contains("plugin: \"v2ray-plugin\""));
    assertTrue(ss.clashYamlBlock.contains("tls: true"));

    VeilProxySubscriptionManager.ProxyNode hy2 = nodes.get(4);
    assertEquals("hysteria2", hy2.type);
    assertTrue(hy2.clashYamlBlock.contains("obfs: \"salamander\""));
    assertTrue(hy2.clashYamlBlock.contains("skip-cert-verify: true"));

    VeilProxySubscriptionManager.ProxyNode tuic = nodes.get(5);
    assertEquals("tuic", tuic.type);
    assertTrue(tuic.clashYamlBlock.contains("congestion-controller: \"bbr\""));
    assertTrue(tuic.clashYamlBlock.contains("udp-relay-mode: \"native\""));
    assertTrue(tuic.clashYamlBlock.contains("skip-cert-verify: true"));

    String yamlWithFake =
        "proxies:\n"
            + "  - {name: 剩余流量100G, type: ss, server: 127.0.0.1, port: 80, cipher: aes-128-gcm, password: a}\n"
            + "  - name: 过期时间\n    type: trojan\n    server: localhost\n    port: 443\n    password: b\n"
            + "  - name: RealNode\n    type: trojan\n    server: real.example.com\n    port: 443\n    password: c\n";
    List<VeilProxySubscriptionManager.ProxyNode> filteredYaml =
        VeilProxySubscriptionManager.parseSubscriptionContent("sub_fake", yamlWithFake);
    assertEquals(1, filteredYaml.size());
    assertEquals("RealNode", filteredYaml.get(0).name);
  }

  @Test
  public void proxyNodePickerReturnsToParentContainerSheetAndGeckoPortDisplay() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20018);

    // 1. Verify OverlayStackManager modal lifecycle ordering with pure AcidOverlay mocks
    OverlayStackManager stack = new OverlayStackManager();
    final boolean[] parentShowing = new boolean[] {false};
    final boolean[] childShowing = new boolean[] {false};
    final int[] parentShowCount = new int[] {0};
    AcidOverlay parent =
        new AcidOverlay() {
          @Override
          public boolean isShowing() {
            return parentShowing[0];
          }

          @Override
          public void show() {
            parentShowing[0] = true;
            parentShowCount[0]++;
          }

          @Override
          public void dismiss() {
            parentShowing[0] = false;
          }

          @Override
          public void applyTheme(boolean dark) {}

          @Override
          public boolean handleBackPressed() {
            dismiss();
            return true;
          }
        };
    AcidOverlay child =
        new AcidOverlay() {
          @Override
          public boolean isShowing() {
            return childShowing[0];
          }

          @Override
          public void show() {
            childShowing[0] = true;
          }

          @Override
          public void dismiss() {
            childShowing[0] = false;
          }

          @Override
          public void applyTheme(boolean dark) {}

          @Override
          public boolean handleBackPressed() {
            dismiss();
            return true;
          }
        };
    stack.registerModal(parent);
    stack.registerModal(child);
    stack.openRootModal(parent);
    assertTrue(parent.isShowing());
    stack.pushModal(parent, child);
    assertFalse("Parent modal must be suspended when child is pushed", parent.isShowing());
    assertTrue("Child modal must be visible after pushModal", child.isShowing());
    assertTrue(stack.handleBackPressed());
    assertFalse(child.isShowing());
    stack.dismissAllModals();
    assertFalse(parent.isShowing());
    assertFalse(child.isShowing());
    assertEquals(1, parentShowCount[0]);

    // 2. Verify VeilProxySubscriptionSheet.handleNodeChosen routes through handleBackPressed()
    //    (which triggers OverlayStackManager.popToParentModal) rather than calling dismiss() directly
    File subSheetFile = resolveGeckoAppFile("src/main/java/com/acid/browser/VeilProxySubscriptionSheet.java");
    String subSheetSrc =
        new String(Files.readAllBytes(subSheetFile.toPath()), StandardCharsets.UTF_8);
    int handleIdx = subSheetSrc.indexOf("private void handleNodeChosen(");
    assertTrue("handleNodeChosen must exist", handleIdx >= 0);
    int nextMethodIdx = subSheetSrc.indexOf("private void startSinglePurityProbe(", handleIdx);
    assertTrue(nextMethodIdx > handleIdx);
    String handleChosenBody = subSheetSrc.substring(handleIdx, nextMethodIdx);

    int pickerIfIdx = handleChosenBody.indexOf("if (mPickerMode && mPickerListener != null)");
    assertTrue("Picker branch must exist in handleNodeChosen", pickerIfIdx >= 0);
    int pickerReturnIdx = handleChosenBody.indexOf("return;", pickerIfIdx);
    assertTrue(pickerReturnIdx > pickerIfIdx);
    String pickerBranch = handleChosenBody.substring(pickerIfIdx, pickerReturnIdx);

    int onSelectedIdx = pickerBranch.indexOf("l.onNodeSelected(node);");
    int handleBackIdx = pickerBranch.indexOf("if (!handleBackPressed())");
    assertTrue("Picker branch must invoke l.onNodeSelected(node)", onSelectedIdx >= 0);
    assertTrue("Picker branch must pop back via handleBackPressed()", handleBackIdx > onSelectedIdx);
    assertTrue(
        "Picker branch must clear mPickerMode before returning",
        pickerBranch.contains("mPickerMode = false;"));
    assertTrue(
        "Picker branch must clear mPickerListener before returning",
        pickerBranch.contains("mPickerListener = null;"));
    assertTrue(
        "VeilProxySubscriptionSheet.dismiss() must clear picker state when dismissed",
        subSheetSrc.contains("public void dismiss()") && subSheetSrc.contains("if (wasShowing)"));

    // 3. Verify OverlayStackManager.popToParentModal restores parent sheet without resetting root page
    File overlayMgrFile = resolveGeckoAppFile("src/main/java/com/acid/browser/OverlayStackManager.java");
    String overlayMgrSrc =
        new String(Files.readAllBytes(overlayMgrFile.toPath()), StandardCharsets.UTF_8);
    int popIdx = overlayMgrSrc.indexOf("private void popToParentModal(");
    assertTrue(popIdx >= 0);
    int popEndIdx = overlayMgrSrc.indexOf("public void notifyViewportShown(", popIdx);
    String popBody = overlayMgrSrc.substring(popIdx, popEndIdx);
    assertTrue(popBody.contains("parentSheet.show();"));
    assertTrue(popBody.contains("parentSheet.refreshActivePage();"));
    assertFalse(
        "popToParentModal must never call onResetToRootPage() on parent",
        popBody.contains("onResetToRootPage"));

    // 4. Verify VeilContainerSheet preserves sub-page stack on show(), suppresses WebView warning
    //    in Gecko mode, and resolves VeilGeckoRuntime mixed port for top status hero card
    File containerSheetFile = resolveGeckoAppFile("src/main/java/com/acid/browser/VeilContainerSheet.java");
    String containerSheetSrc =
        new String(Files.readAllBytes(containerSheetFile.toPath()), StandardCharsets.UTF_8);
    int showIdx = containerSheetSrc.indexOf("public void show()");
    int showEndIdx = containerSheetSrc.indexOf("public void renderContent()", showIdx);
    String showBody = containerSheetSrc.substring(showIdx, showEndIdx);
    assertTrue(showBody.contains("if (getPageDepth() == 0)"));
    assertTrue(showBody.contains("refreshActivePage();"));
    assertTrue(containerSheetSrc.contains("if (!geckoMode && !VeilContainerManager.isMultiProfileSupported())"));
    assertTrue(containerSheetSrc.contains("geckoRuntime.getResolvedLocalMixedPort(activeC.id)"));
  }

  @Test
  public void mihomoProcessHomeDirsAreIsolatedAndStaleTempArtifactsCleaned() throws Exception {
    File tempWorkDir = Files.createTempDirectory("veil_mihomo_test").toFile();
    File staleProbeDir = new File(tempWorkDir, "home_probe_99");
    File staleDelayDir = new File(tempWorkDir, "home_delay_88");
    File staleBatchYaml = new File(tempWorkDir, "batch_99.yaml");
    File staleDelayYaml = new File(tempWorkDir, "delay_88.yaml");
    File keepMultiDir = new File(tempWorkDir, "home_multi");
    assertTrue(staleProbeDir.mkdirs());
    assertTrue(staleDelayDir.mkdirs());
    assertTrue(keepMultiDir.mkdirs());
    Files.write(new File(staleProbeDir, "cache.db").toPath(), new byte[] {1, 2, 3});
    Files.write(staleBatchYaml.toPath(), "test".getBytes(StandardCharsets.UTF_8));
    Files.write(staleDelayYaml.toPath(), "test".getBytes(StandardCharsets.UTF_8));

    VeilMihomoEngine engine = new VeilMihomoEngine(new File(tempWorkDir, "libmihomo.so"), tempWorkDir);
    assertFalse("Stale home_probe_* dir must be cleaned on init", staleProbeDir.exists());
    assertFalse("Stale home_delay_* dir must be cleaned on init", staleDelayDir.exists());
    assertFalse("Stale batch_*.yaml must be cleaned on init", staleBatchYaml.exists());
    assertFalse("Stale delay_*.yaml must be cleaned on init", staleDelayYaml.exists());
    assertTrue("Resident home_multi dir must not be deleted", keepMultiDir.exists());

    Set<String> distinctPaths = new HashSet<>(Arrays.asList(
        engine.getMultiHomeDir().getAbsolutePath(),
        engine.getSingleHomeDir().getAbsolutePath(),
        engine.getProbeHomeDir(1).getAbsolutePath(),
        engine.getProbeHomeDir(2).getAbsolutePath(),
        engine.getDelayHomeDir(3).getAbsolutePath()
    ));
    assertEquals("Every Mihomo process role must receive a unique -d home dir", 5, distinctPaths.size());
    assertEquals("home_multi", engine.getMultiHomeDir().getName());
    assertEquals("home_single", engine.getSingleHomeDir().getName());
    assertEquals("home_probe_1", engine.getProbeHomeDir(1).getName());
    assertEquals("home_delay_3", engine.getDelayHomeDir(3).getName());
  }

  @Test
  public void subscriptionManagerDeferredProbeSaveAndFlushPersistence() throws Exception {
    File storageFile = File.createTempFile("veil_subs_test", ".json");
    assertTrue(storageFile.delete());
    VeilProxySubscriptionManager mgr = new VeilProxySubscriptionManager(storageFile);
    try {
      VeilProxySubscriptionManager.FetchResult added = mgr.addManualSubscription(
          "TestSub",
          "vless://11111111-1111-1111-1111-111111111111@edge.example.com:443?security=tls#EdgeNode\n"
      );
      assertTrue(added.ok);
      assertEquals(1, added.nodeCount);

      List<VeilProxySubscriptionManager.ProxyNode> nodes =
          mgr.listNodes(null, "", VeilProxySubscriptionManager.SORT_DEFAULT);
      assertEquals(1, nodes.size());
      VeilProxySubscriptionManager.ProxyNode node = nodes.get(0);

      final AtomicInteger listenerCalls = new AtomicInteger(0);
      final CountDownLatch flushLatch = new CountDownLatch(1);
      mgr.addListener(new VeilProxySubscriptionManager.OnSubscriptionsChangedListener() {
        @Override
        public void onSubscriptionsChanged() {
          listenerCalls.incrementAndGet();
          flushLatch.countDown();
        }
      });

      VeilProxySubscriptionManager.ProxyNode updated = new VeilProxySubscriptionManager.ProxyNode(
          node.id, node.subscriptionId, node.name, node.type, node.server, node.port,
          node.rawProxyUrl, node.clashYamlBlock,
          87L, 94, "原生住宅", "203.0.113.10", "US", "Los Angeles", "AT&T",
          "America/Los_Angeles", "Clean (ipquery)", System.currentTimeMillis()
      );
      mgr.updateSingleNodeProbeResultDeferred(updated);

      // Immediately readable in memory without firing full UI listener storm
      VeilProxySubscriptionManager.ProxyNode inMem = mgr.getNode(node.id);
      assertNotNull(inMem);
      assertEquals(87L, inMem.latencyMs);
      assertEquals("203.0.113.10", inMem.exitIp);
      assertEquals(0, listenerCalls.get());

      mgr.flushPendingSaveAsync();
      assertTrue("flushPendingSaveAsync must fire notifyChanged once", flushLatch.await(3, TimeUnit.SECONDS));
      assertEquals(1, listenerCalls.get());

      VeilProxySubscriptionManager reloaded = new VeilProxySubscriptionManager(storageFile);
      try {
        VeilProxySubscriptionManager.ProxyNode persisted = reloaded.getNode(node.id);
        assertNotNull(persisted);
        assertEquals(87L, persisted.latencyMs);
        assertEquals("203.0.113.10", persisted.exitIp);
        assertEquals(94, persisted.purityScore);
      } finally {
        reloaded.shutdown();
      }
    } finally {
      mgr.shutdown();
      storageFile.delete();
    }
  }

  @Test
  public void proxyManagerDedicatedTestExecutorAndIpifyAndVpnSafety() throws Exception {
    VeilProxyManager pm = new VeilProxyManager(null, null);
    try {
      assertTrue(
          "VeilProxyManager must isolate testProxyAsync on a dedicated mTestExecutor",
          pm.hasDedicatedTestExecutor()
      );
    } finally {
      pm.shutdown();
    }

    assertFalse("isSystemVpnActive(null) must safely return false", VeilNodeProbeManager.isSystemVpnActive(null));
    VeilNodeProbeManager.PurityResult ipify =
        VeilNodeProbeManager.evaluateIpifyJson("{\"ip\":\"198.51.100.42\"}");
    assertTrue(ipify.ok);
    assertEquals("198.51.100.42", ipify.exitIp);
    assertEquals(-1, ipify.score);
    assertEquals("ipify.org", ipify.source);

    File runtimeFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoRuntime.java");
    String runtimeSrc = new String(Files.readAllBytes(runtimeFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(runtimeSrc.contains("mRouteSyncPending"));
    assertTrue(runtimeSrc.contains("isMultiContainerAlive()"));

    File ctrlFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String ctrlSrc = new String(Files.readAllBytes(ctrlFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(ctrlSrc.contains("hasAnyMihomoBoundContainer()"));
    assertTrue(ctrlSrc.contains("!mMihomoEngine.isMultiContainerAlive()"));
  }

  @Test
  public void cookiePrefixNormalizationForSecureAndHostPrefixes() throws Exception {
    // 1. JSON with __Secure- and secure=false must force secure=true
    String jsonInput =
        "[{\"name\":\"__Secure-hark.session_token\",\"value\":\"tok123\",\"domain\":\"hark.com\",\"secure\":false,\"httpOnly\":true},"
            + "{\"name\":\"__Host-csrf\",\"value\":\"csrf456\",\"domain\":\".hark.com\",\"path\":\"/sub\",\"secure\":false}]";
    List<VeilCookieManager.CookieEntry> parsedJson =
        VeilCookieManager.parseImportedCookies(jsonInput, "hark.com");
    assertEquals(2, parsedJson.size());

    VeilCookieManager.CookieEntry secEntry = parsedJson.get(0);
    assertEquals("__Secure-hark.session_token", secEntry.name);
    assertTrue("__Secure- must force secure=true", secEntry.secure);
    assertTrue(secEntry.httpOnly);

    VeilCookieManager.CookieEntry hostEntry = parsedJson.get(1);
    assertEquals("__Host-csrf", hostEntry.name);
    assertTrue("__Host- must force secure=true", hostEntry.secure);
    assertEquals("/", hostEntry.path);
    assertEquals("hark.com", hostEntry.domain);
    JSONObject hostJson = hostEntry.toJson("hark.com", false);
    assertTrue(hostJson.optBoolean("secure", false));
    assertEquals("/", hostJson.optString("path"));
    assertTrue(hostJson.optBoolean("hostOnly", false));
    assertFalse(hostJson.optString("domain").startsWith("."));

    // 2. Header format with __Secure- and __Host-
    List<VeilCookieManager.CookieEntry> parsedHeader =
        VeilCookieManager.parseImportedCookies(
            "__Secure-hark.session_token=tok_hdr; __Host-sid=host_hdr; normal=1",
            ".sub.hark.com");
    assertEquals(3, parsedHeader.size());
    assertTrue(parsedHeader.get(0).secure);
    assertTrue(parsedHeader.get(1).secure);
    assertEquals("/", parsedHeader.get(1).path);
    assertEquals("sub.hark.com", parsedHeader.get(1).domain);
    assertFalse(parsedHeader.get(2).secure);

    // 3. Netscape format with __Host- and __Secure-
    String netscape =
        "#HttpOnly_.hark.com\tTRUE\t/app\tFALSE\t1893456000\t__Host-net\tval1\n"
            + ".hark.com\tTRUE\t/api\tFALSE\t1893456000\t__Secure-net\tval2\n";
    List<VeilCookieManager.CookieEntry> parsedNetscape =
        VeilCookieManager.parseImportedCookies(netscape, "hark.com");
    assertEquals(2, parsedNetscape.size());
    assertTrue(parsedNetscape.get(0).secure);
    assertEquals("/", parsedNetscape.get(0).path);
    assertEquals("hark.com", parsedNetscape.get(0).domain);
    assertTrue(parsedNetscape.get(1).secure);
    assertEquals("/api", parsedNetscape.get(1).path);
  }

  @Test
  public void reflowZoomViewportSpecAndGeckoExtensionAssets() throws Exception {
    File extDir = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/manifest.json")
        .getParentFile();
    File manifestFile = new File(extDir, "manifest.json");
    File reflowScriptFile = new File(extDir, "reflow_zoom.js");
    assertTrue("manifest.json must exist", manifestFile.isFile());
    assertTrue("reflow_zoom.js must exist", reflowScriptFile.isFile());

    String manifestStr = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
    JSONObject manifestJson = new JSONObject(manifestStr);
    JSONArray contentScripts = manifestJson.optJSONArray("content_scripts");
    assertNotNull("manifest.json must declare content_scripts", contentScripts);
    assertTrue("content_scripts must have at least one entry", contentScripts.length() >= 1);
    JSONObject reflowCs = null;
    for (int i = 0; i < contentScripts.length(); i++) {
      JSONObject cs = contentScripts.getJSONObject(i);
      if (cs.getJSONArray("js").toString().contains("reflow_zoom.js")) {
        reflowCs = cs;
        break;
      }
    }
    assertNotNull("content_scripts must declare reflow_zoom.js", reflowCs);
    assertEquals("document_start", reflowCs.optString("run_at"));
    assertFalse("all_frames must be false", reflowCs.optBoolean("all_frames", true));

    String reflowJs = new String(Files.readAllBytes(reflowScriptFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(reflowJs.contains("veil_get_zoom"));
    assertTrue(reflowJs.contains("veil_apply_zoom"));
    assertTrue(reflowJs.contains("MutationObserver"));
    assertTrue(reflowJs.contains("__veil_vp"));
    assertTrue(reflowJs.contains("__veil_zoom_css"));

    // Zoom in: 160% on 1080px @ 3.0x density (360dp) -> layoutWidth = 225, scale = 1.6
    VeilPinchZoom.ViewportSpec zoomIn = VeilPinchZoom.computeViewportSpec(160, 1080, 3.0f, false);
    assertEquals(160, zoomIn.percent);
    assertEquals(225, zoomIn.layoutWidth);
    assertEquals(1.6f, zoomIn.scale, 0.001f);
    assertNotNull(zoomIn.viewportContent);
    assertTrue(zoomIn.viewportContent.contains("width=225"));
    assertTrue(zoomIn.viewportContent.contains("initial-scale=1.6000"));
    assertTrue(zoomIn.viewportContent.contains("minimum-scale=1.6000"));
    assertTrue(zoomIn.viewportContent.contains("maximum-scale=1.6000"));
    assertTrue(zoomIn.viewportContent.contains("user-scalable=no"));
    assertTrue(zoomIn.overflowCss.contains("overflow-x:hidden!important"));
    assertTrue(zoomIn.overflowCss.contains("overflow-wrap:anywhere!important"));
    assertTrue(zoomIn.overflowCss.contains("pre,code,kbd,samp"));
    assertTrue(zoomIn.overflowCss.contains("img,video,svg,table"));

    // Zoom out: 75% on 1080px @ 3.0x density -> layoutWidth = 480, scale = 0.75
    VeilPinchZoom.ViewportSpec zoomOut = VeilPinchZoom.computeViewportSpec(75, 1080, 3.0f, false);
    assertEquals(75, zoomOut.percent);
    assertEquals(480, zoomOut.layoutWidth);
    assertEquals(0.75f, zoomOut.scale, 0.001f);
    assertNotNull(zoomOut.viewportContent);
    assertTrue(zoomOut.viewportContent.contains("width=480"));
    assertTrue(zoomOut.viewportContent.contains("initial-scale=0.7500"));
    assertTrue(zoomOut.overflowCss.contains("overflow-x:hidden!important"));

    // Default 100% reset spec
    VeilPinchZoom.ViewportSpec resetSpec = VeilPinchZoom.computeViewportSpec(100, 1080, 3.0f, false);
    assertEquals(100, resetSpec.percent);
    assertEquals(0, resetSpec.layoutWidth);
    assertEquals(1.0f, resetSpec.scale, 0.001f);
    assertNull(resetSpec.viewportContent);
    assertEquals("", resetSpec.overflowCss);

    // Desktop mode 150% -> layoutWidth = round(1280 * 100 / 150) = 853
    VeilPinchZoom.ViewportSpec deskSpec = VeilPinchZoom.computeViewportSpec(150, 1080, 3.0f, true);
    assertEquals(853, deskSpec.layoutWidth);
    assertEquals(360f / 853f, deskSpec.scale, 0.001f);

    // Magnetic snap & URL eligibility
    assertEquals(100, VeilPinchZoom.snapPercent(97f));
    assertEquals(100, VeilPinchZoom.snapPercent(104f));
    assertEquals(160, VeilPinchZoom.snapPercent(162f));
    assertTrue(VeilPinchZoom.isEligibleZoomUrl("https://pi.ziro.eu.cc/chat"));
    assertFalse(VeilPinchZoom.isEligibleZoomUrl("acid://home"));
    assertFalse(VeilPinchZoom.isEligibleZoomUrl("about:blank"));

    // Verify GeckoView pinch-zoom wiring in BrowserController & VeilGeckoRuntime
    File ctrlFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String ctrlSrc = new String(Files.readAllBytes(ctrlFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(ctrlSrc.contains("VeilPinchZoom.attachToGeckoView("));
    assertTrue(ctrlSrc.contains("applyPageReflowZoom("));

    File runtimeFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoRuntime.java");
    String runtimeSrc = new String(Files.readAllBytes(runtimeFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(runtimeSrc.contains("public void applyPageReflowZoom("));

    // Verify GeckoView lifecycle & black-screen recovery guards + cache-bypass reload
    assertTrue(ctrlSrc.contains("onKill("));
    assertTrue(ctrlSrc.contains("onCrash("));
    assertTrue(ctrlSrc.contains("onFirstContentfulPaint("));
    assertTrue(ctrlSrc.contains("coverUntilFirstPaint("));
    assertTrue(ctrlSrc.contains("LOAD_FLAGS_BYPASS_CACHE"));
    assertTrue(ctrlSrc.contains("reloadActiveTabBypassCache("));

    File pinchFile = resolveGeckoAppFile("src/main/java/com/acid/browser/VeilPinchZoom.java");
    String pinchSrc = new String(Files.readAllBytes(pinchFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(pinchSrc.contains("hideIndicatorImmediately("));
    assertTrue(pinchSrc.contains("Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL"));
  }

  @Test
  public void geckoAutomationBridgeAndMcpSchemaContract() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20018);

    // 1. MCP tools/list excludes bash while internal OpenAI schema keeps bash
    JSONArray openAiTools = AcidSandboxTools.buildToolsSchema();
    JSONArray mcpTools = AcidSandboxTools.buildMcpToolsList();
    boolean openAiHasBash = false;
    for (int i = 0; i < openAiTools.length(); i++) {
      JSONObject fn = openAiTools.getJSONObject(i).optJSONObject("function");
      if (fn != null && "bash".equals(fn.optString("name"))) {
        openAiHasBash = true;
      }
    }
    assertTrue(openAiHasBash);

    JSONObject mcpBrowser = null;
    for (int i = 0; i < mcpTools.length(); i++) {
      JSONObject tool = mcpTools.getJSONObject(i);
      String name = tool.optString("name");
      assertFalse("MCP tools/list must not expose bash", "bash".equals(name));
      if ("browser".equals(name)) {
        mcpBrowser = tool;
      }
    }
    assertNotNull(mcpBrowser);
    JSONObject props = mcpBrowser.getJSONObject("inputSchema").getJSONObject("properties");
    JSONArray actions = props.getJSONObject("action").getJSONArray("enum");
    Set<String> actionSet = new HashSet<>();
    for (int i = 0; i < actions.length(); i++) {
      actionSet.add(actions.getString(i));
    }
    for (String req : Arrays.asList("read", "drag", "press", "batch", "containers", "container_create", "container_update", "cookies", "tabs", "back", "reload")) {
      assertTrue("Missing browser action: " + req, actionSet.contains(req));
    }
    for (String p : Arrays.asList("tab_id", "container_id", "background", "from_x", "from_y", "to_x", "to_y", "key", "steps", "max_chars", "include_links", "name", "proxy_mode", "proxy_url", "op", "domain", "cookies")) {
      assertTrue("Missing browser property: " + p, props.has(p));
    }

    // 2. WebAutomationDriver preserves GECKO_JS_BRIDGE_UNAVAILABLE in eval/wait/fallback instead of SYNTAX_ERROR/INVALID_ARGUMENT
    final BrowserController.TabSession geckoTab = new BrowserController.TabSession(42, null, "veil_c1");
    geckoTab.usingGecko = true;
    geckoTab.url = "https://example.org/survey";
    geckoTab.title = "Example Survey";
    geckoTab.isLoading = false;
    geckoTab.progress = 100;

    WebAutomationDriver driver = new WebAutomationDriver(null, new WebAutomationDriver.AutomationHost() {
      @Override public BrowserController.TabSession getActiveTab() { return geckoTab; }
      @Override public BrowserController.TabSession getTargetTab() { return geckoTab; }
      @Override public boolean isTargetTabActive() { return true; }
      @Override public boolean isTargetDesktopMode() { return false; }
      @Override public boolean isDesktopMode() { return false; }
      @Override public boolean isSomEnabled() { return false; }
      @Override public UserscriptManager getUserscriptManager() { return null; }
      @Override public AgentOverlayView getOverlayView() { return null; }
      @Override public void loadUrl(String url) {}
      @Override public void emitLog(String message) {}
      @Override public String normalizeUrl(String raw) { return raw; }
      @Override public int getBlockedDeepLinksCount() { return 0; }
      @Override public String getLastBlockedDeepLink() { return ""; }
      @Override public int getTriggeredDownloadsCount() { return 0; }
      @Override public String getLastTriggeredDownloadInfo() { return ""; }
    });

    JSONObject evalRes = new JSONObject(driver.evaluateJsAsync("document.title", 500L));
    assertFalse(evalRes.optBoolean("ok", true));
    assertEquals("GECKO_JS_BRIDGE_UNAVAILABLE", evalRes.optString("error_code"));

    JSONObject waitRes = driver.waitConditionSync("stable", null, 100L, 400L, false);
    assertFalse(waitRes.optBoolean("satisfied", true));
    assertEquals("GECKO_JS_BRIDGE_UNAVAILABLE", waitRes.optString("error_code"));

    JSONObject obsRes = driver.observeSync(false, false, false);
    assertFalse(obsRes.optBoolean("ok", true));
    assertEquals("GECKO_JS_BRIDGE_UNAVAILABLE", obsRes.optString("error_code"));
    assertEquals("https://example.org/survey", obsRes.getJSONObject("partial").optString("url"));
    assertEquals("Example Survey", obsRes.getJSONObject("partial").optString("title"));
    assertEquals("gecko", obsRes.getJSONObject("partial").optString("engine"));

    // 3. Manifest, gecko_automation.js, VeilGeckoRuntime & BrowserController wiring checks
    File manifestFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/manifest.json");
    String manifestSrc = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(manifestSrc.contains("'unsafe-eval'"));
    assertTrue(manifestSrc.contains("gecko_automation.js"));

    File autoJsFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/gecko_automation.js");
    assertTrue(autoJsFile.isFile());
    String autoJsSrc = new String(Files.readAllBytes(autoJsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(autoJsSrc.contains("veil_eval"));
    assertTrue(autoJsSrc.contains("veil_frame_observe"));
    assertTrue(autoJsSrc.contains("veil_frame_act"));

    File runtimeFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoRuntime.java");
    String runtimeSrc = new String(Files.readAllBytes(runtimeFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(runtimeSrc.contains("evaluateJsInGeckoTabSync("));
    assertTrue(runtimeSrc.contains("observeCrossOriginFramesSync("));
    assertTrue(runtimeSrc.contains("actInCrossOriginFrameSync("));

    File ctrlFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String ctrlSrc = new String(Files.readAllBytes(ctrlFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(ctrlSrc.contains("goBackInTab("));
    assertTrue(ctrlSrc.contains("reloadTab("));
    assertTrue(ctrlSrc.contains("recoverGeckoTabSession("));
    assertTrue(ctrlSrc.contains("cancelPendingPermissionsForTab("));
    assertTrue(ctrlSrc.contains("if (!active.geckoFirstPaintDone)"));

    File promptFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoPromptHelper.java");
    String promptSrc = new String(Files.readAllBytes(promptFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(promptSrc.contains("dismissPromptsForSession("));
    assertTrue(promptSrc.contains("dismissAllPrompts("));

    assertTrue(runtimeSrc.contains("exportContainerCookies("));
    assertTrue(runtimeSrc.contains("importContainerCookies("));
    assertTrue(runtimeSrc.contains("clearContainerCookies("));
    assertTrue(runtimeSrc.contains("clearCookiesSync("));

    // 4. Unified tabs(list) engine label resolution
    BrowserController.TabSession homeTab = new BrowserController.TabSession(1, null, "default");
    homeTab.url = BrowserController.HOME_URL;
    homeTab.usingGecko = false;
    assertEquals("internal-home", AcidSandboxTools.resolveTabEngineLabel(homeTab));

    BrowserController.TabSession lazyGeckoTab = new BrowserController.TabSession(2, null, "c1");
    lazyGeckoTab.url = "https://example.com";
    lazyGeckoTab.usingGecko = false;
    lazyGeckoTab.pendingLazyLoad = true;
    assertEquals("gecko-lazy", AcidSandboxTools.resolveTabEngineLabel(lazyGeckoTab));

    assertEquals("gecko", AcidSandboxTools.resolveTabEngineLabel(geckoTab));
  }

  @Test
  public void clickAsyncTabPollingAndBridgeAutoRecoveryAndCookiesNormalization() throws Exception {
    // 1. Verify AcidSandboxTools.cookies normalizes container_id -> VeilGeckoRuntime.contextIdForContainer
    File toolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String toolsSrc = new String(Files.readAllBytes(toolsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(toolsSrc.contains("VeilGeckoRuntime.contextIdForContainer(containerId)"));
    assertTrue(toolsSrc.contains("rt.exportContainerCookies(geckoCtxId"));
    assertTrue(toolsSrc.contains("rt.importContainerCookies(geckoCtxId"));
    assertTrue(toolsSrc.contains("rt.clearContainerCookies(geckoCtxId"));

    // 2. Verify bridge recoverable error detection and single transparent retry
    assertTrue(WebAutomationDriver.isBridgeRecoverableError(
        "{\"ok\":false,\"error\":\"JS_EVAL_ERROR\",\"message\":\"TypeError: can't access property \\\"prepareClick\\\", window.__acidBridge is undefined\"}"));
    assertTrue(WebAutomationDriver.isBridgeRecoverableError("{\"ok\":false,\"error\":\"GECKO_TAB_NOT_FOUND\"}"));
    assertTrue(WebAutomationDriver.isBridgeRecoverableError(""));
    assertFalse(WebAutomationDriver.isBridgeRecoverableError("{\"ok\":false,\"error\":\"RENDERER_BUSY\"}"));
    assertFalse(WebAutomationDriver.isBridgeRecoverableError("{\"ok\":false,\"error\":\"ELEMENT_NOT_FOUND\"}"));

    final BrowserController.TabSession tab = new BrowserController.TabSession(11, null, "c3");
    tab.usingGecko = true;
    tab.url = "https://www.weizhuan365.com/#/tasks";
    tab.title = "Tasks";
    final List<Integer> tabIds = Collections.synchronizedList(new java.util.ArrayList<>(Arrays.asList(11)));
    final AtomicInteger injectCalls = new AtomicInteger(0);
    final AtomicInteger prepareCalls = new AtomicInteger(0);
    final AtomicInteger jsClickCalls = new AtomicInteger(0);

    WebAutomationDriver driver = new WebAutomationDriver(null, new WebAutomationDriver.AutomationHost() {
      @Override public BrowserController.TabSession getActiveTab() { return tab; }
      @Override public BrowserController.TabSession getTargetTab() { return tab; }
      @Override public boolean isTargetTabActive() { return false; }
      @Override public boolean isTargetDesktopMode() { return false; }
      @Override public boolean isDesktopMode() { return false; }
      @Override public boolean isSomEnabled() { return false; }
      @Override public UserscriptManager getUserscriptManager() { return null; }
      @Override public AgentOverlayView getOverlayView() { return null; }
      @Override public void loadUrl(String url) {}
      @Override public void emitLog(String message) {}
      @Override public int getBlockedDeepLinksCount() { return 0; }
      @Override public String getLastBlockedDeepLink() { return ""; }
      @Override public int getTriggeredDownloadsCount() { return 0; }
      @Override public String getLastTriggeredDownloadInfo() { return ""; }
      @Override public List<Integer> getTabIds() {
        synchronized (tabIds) {
          return new java.util.ArrayList<>(tabIds);
        }
      }
    }) {
      @Override
      protected boolean injectBridgeScriptSync() {
        injectCalls.incrementAndGet();
        return true;
      }

      @Override
      public String evaluateJsSync(String jsExpr, long timeoutMs) {
        if (jsExpr.contains("window.__acidBridge.__initialized")) {
          return "ok";
        }
        if (jsExpr.contains("prepareClick")) {
          int attempt = prepareCalls.incrementAndGet();
          if (attempt == 1) {
            return "{\"ok\":false,\"error\":\"JS_EVAL_ERROR\",\"message\":\"TypeError: can't access property \\\"prepareClick\\\", window.__acidBridge is undefined\"}";
          }
          return "{\"ok\":true,\"cssX\":120,\"cssY\":240,\"vvWidth\":360,\"ref\":\"e5\",\"label\":\"立即参与\",\"revisionBefore\":10,\"urlBefore\":\"https://www.weizhuan365.com/#/tasks\"}";
        }
        if (jsExpr.contains("jsClick")) {
          jsClickCalls.incrementAndGet();
          // Simulate SPA XHR -> async window.open creating tab 12 after 280ms
          new Thread(() -> {
            try { Thread.sleep(280L); } catch (InterruptedException ignored) {}
            tabIds.add(12);
          }).start();
          return "{\"ok\":true,\"ref\":\"e5\",\"label\":\"立即参与\",\"verified\":false,\"hit\":{\"ok\":true},\"effect\":{\"changed\":false,\"dom_mutations\":0,\"url_changed\":false}}";
        }
        if (jsExpr.contains("getState")) {
          return "{\"revision\":10,\"url\":\"https://www.weizhuan365.com/#/tasks\",\"activeTag\":\"BUTTON\",\"activeId\":\"\"}";
        }
        return "{}";
      }
    };

    JSONObject clickOpts = new JSONObject();
    clickOpts.put("ref", "e5");
    JSONObject res = driver.clickTargetSync(clickOpts, false);
    assertTrue("Expected clickTargetSync to succeed after transparent bridge re-injection", res.optBoolean("ok", false));
    assertEquals(1, injectCalls.get());
    assertEquals(2, prepareCalls.get());
    assertEquals(1, jsClickCalls.get());
    assertTrue("Expected verified=true once async tab opened", res.optBoolean("verified", false));
    assertEquals(12, res.optInt("opened_tab_id", -1));
    JSONObject eff = res.getJSONObject("effect");
    assertTrue(eff.optBoolean("changed", false));
    assertTrue(eff.optBoolean("tab_opened", false));
    assertEquals(12, eff.optInt("opened_tab_id", -1));

    // 3. Verify immediate DOM mutation exits fast without waiting 900ms polling window
    WebAutomationDriver fastDriver = new WebAutomationDriver(null, new WebAutomationDriver.AutomationHost() {
      @Override public BrowserController.TabSession getActiveTab() { return tab; }
      @Override public BrowserController.TabSession getTargetTab() { return tab; }
      @Override public boolean isTargetTabActive() { return false; }
      @Override public UserscriptManager getUserscriptManager() { return null; }
      @Override public AgentOverlayView getOverlayView() { return null; }
      @Override public void loadUrl(String url) {}
      @Override public void emitLog(String message) {}
      @Override public boolean isSomEnabled() { return false; }
      @Override public boolean isDesktopMode() { return false; }
      @Override public int getBlockedDeepLinksCount() { return 0; }
      @Override public String getLastBlockedDeepLink() { return ""; }
      @Override public int getTriggeredDownloadsCount() { return 0; }
      @Override public String getLastTriggeredDownloadInfo() { return ""; }
      @Override public List<Integer> getTabIds() { return Arrays.asList(11); }
    }) {
      @Override
      public String evaluateJsSync(String jsExpr, long timeoutMs) {
        if (jsExpr.contains("window.__acidBridge.__initialized")) return "ok";
        if (jsExpr.contains("prepareClick")) {
          return "{\"ok\":true,\"cssX\":10,\"cssY\":20,\"vvWidth\":360,\"ref\":\"e1\",\"label\":\"Next\",\"revisionBefore\":1,\"urlBefore\":\"https://example.org/\"}";
        }
        if (jsExpr.contains("jsClick")) {
          return "{\"ok\":true,\"ref\":\"e1\",\"label\":\"Next\",\"verified\":true,\"hit\":{\"ok\":true},\"effect\":{\"changed\":true,\"dom_mutations\":3,\"url_changed\":false}}";
        }
        return "{}";
      }
    };
    long t0 = System.nanoTime();
    JSONObject fastRes = fastDriver.clickTargetSync(clickOpts, false);
    long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
    assertTrue(fastRes.optBoolean("ok", false));
    assertTrue("Immediate DOM change must not sleep 900ms (elapsed=" + elapsedMs + "ms)", elapsedMs < 400L);
  }

  @Test
  public void containerCreateAndUpdateManualSocks5PersistsAndSyncsRoutes() throws Exception {
    final String manualSocks5 = "socks5://user:pass@49.7.119.247:5888";

    // 1. Explicit proxy_mode="manual" + proxy_url
    JSONObject explicitManual = new JSONObject();
    explicitManual.put("name", "微赚5号(北京)");
    explicitManual.put("proxy_mode", "manual");
    explicitManual.put("proxy_url", manualSocks5);
    AcidSandboxTools.ResolvedContainerProxyArgs resExplicit =
        AcidSandboxTools.resolveContainerProxyArgs(explicitManual, false, "");
    assertNull(resExplicit.error);
    assertEquals("manual", resExplicit.proxyMode);
    assertEquals(manualSocks5, resExplicit.proxyUrl);

    // 2. Omitted proxy_mode with non-empty proxy_url auto-infers "manual" (never wipes proxy_url)
    JSONObject inferredManual = new JSONObject();
    inferredManual.put("name", "微赚5号(北京)");
    inferredManual.put("proxy_url", manualSocks5);
    AcidSandboxTools.ResolvedContainerProxyArgs resInferred =
        AcidSandboxTools.resolveContainerProxyArgs(inferredManual, false, "");
    assertNull(resInferred.error);
    assertEquals("manual", resInferred.proxyMode);
    assertEquals(manualSocks5, resInferred.proxyUrl);

    // 3. Explicit proxy_mode="direct" + non-empty proxy_url fails explicitly instead of silent wipe
    JSONObject conflicting = new JSONObject();
    conflicting.put("proxy_mode", "direct");
    conflicting.put("proxy_url", manualSocks5);
    AcidSandboxTools.ResolvedContainerProxyArgs resConflicting =
        AcidSandboxTools.resolveContainerProxyArgs(conflicting, false, "");
    assertNotNull(resConflicting.error);
    assertTrue(resConflicting.error.contains("CONFLICTING_PROXY_ARGS"));

    // 4. Persistence round-trip via VeilContainerManager (matches VeilContainerSheet UI draftProxy[0])
    File tmpDir = Files.createTempDirectory("veil-container-test").toFile();
    File containersFile = new File(tmpDir, "veil_containers.json");
    File legacyFile = new File(tmpDir, "veil_container_env.json");
    VeilContainerManager cm = new VeilContainerManager(containersFile, legacyFile);
    try {
      VeilContainerManager.Container c1 = cm.createContainerWithProfileAndColor(
          "微赚5号(北京)", null, null, resExplicit.proxyUrl, true);
      assertTrue(c1.hasProxy());
      assertEquals(manualSocks5, c1.proxyUrl);
      assertEquals(manualSocks5, c1.profile.proxyUrl);
      assertTrue(cm.saveSync());

      // Reload from disk (simulating UI reopen / app restart)
      VeilContainerManager reloaded = new VeilContainerManager(containersFile, legacyFile);
      try {
        VeilContainerManager.Container loadedC1 = reloaded.getContainer(c1.id);
        assertNotNull(loadedC1);
        assertEquals(manualSocks5, loadedC1.proxyUrl);
        assertEquals(manualSocks5, loadedC1.profile.proxyUrl);
        assertTrue(loadedC1.hasProxy());
      } finally {
        reloaded.shutdown();
      }

      // 5. container_update repairs a direct container to manual socks5 and persists to disk
      VeilContainerManager.Container cDirect = cm.createContainerWithProfileAndColor(
          "待更新容器", null, null, "", true);
      assertFalse(cDirect.hasProxy());
      JSONObject updateArgs = new JSONObject();
      updateArgs.put("container_id", "veil_" + cDirect.id);
      updateArgs.put("proxy_mode", "manual");
      updateArgs.put("proxy_url", manualSocks5);
      String normCid = AcidSandboxTools.normalizeContainerIdArg(cm, updateArgs.getString("container_id"));
      assertEquals(cDirect.id, normCid);
      assertEquals("default", AcidSandboxTools.normalizeContainerIdArg(cm, "veil_default"));

      AcidSandboxTools.ResolvedContainerProxyArgs resUpdate =
          AcidSandboxTools.resolveContainerProxyArgs(updateArgs, true, cDirect.proxyUrl);
      assertNull(resUpdate.error);
      assertEquals(manualSocks5, resUpdate.proxyUrl);
      cm.updateContainer(normCid, "微赚5号(北京)", cDirect.profile, resUpdate.proxyUrl, true);
      assertTrue(cm.saveSync());

      VeilContainerManager reloaded2 = new VeilContainerManager(containersFile, legacyFile);
      try {
        VeilContainerManager.Container loadedUpdated = reloaded2.getContainer(cDirect.id);
        assertNotNull(loadedUpdated);
        assertEquals("微赚5号(北京)", loadedUpdated.label);
        assertEquals(manualSocks5, loadedUpdated.proxyUrl);
        assertEquals(manualSocks5, loadedUpdated.profile.proxyUrl);
      } finally {
        reloaded2.shutdown();
      }
    } finally {
      cm.shutdown();
    }

    // 6. Verify endpoint spec + authenticated local VeilProxyTunnel loopback spec
    VeilProxyTunnel.ProxyEndpoint ep = VeilProxyTunnel.ProxyEndpoint.parse(manualSocks5);
    assertNotNull(ep);
    assertTrue(ep.hasAuth());
    JSONObject directSpec = VeilGeckoRuntime.buildEndpointSpec(ep);
    assertEquals("socks", directSpec.getString("type"));
    assertEquals("49.7.119.247", directSpec.getString("host"));
    assertEquals(5888, directSpec.getInt("port"));
    assertTrue(directSpec.getBoolean("proxyDNS"));
    assertEquals("user", directSpec.getString("username"));
    assertEquals("pass", directSpec.getString("password"));

    VeilProxyTunnel tunnel = new VeilProxyTunnel(ep);
    try {
      assertTrue(tunnel.isOpen());
      assertTrue(tunnel.getPort() > 0);
      JSONObject localSpec = VeilGeckoRuntime.buildLocalHttpTunnelSpec(tunnel.getPort());
      assertEquals("http", localSpec.getString("type"));
      assertEquals("127.0.0.1", localSpec.getString("host"));
      assertEquals(tunnel.getPort(), localSpec.getInt("port"));
      assertTrue(localSpec.getBoolean("proxyDNS"));
    } finally {
      tunnel.close();
    }

    // 7. Verify AcidSandboxTools source wires container_update + saveSync
    File toolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String toolsSrc = new String(Files.readAllBytes(toolsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(toolsSrc.contains("\"container_update\".equals(action)"));
    assertTrue(toolsSrc.contains("cm.saveSync()"));
    assertTrue(toolsSrc.contains("mController.updateContainerAndSync("));
  }

  @Test
  public void beta15AutoplayBackgroundParallelSpeedAndAccuracyContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20018);

    // A. Autoplay permissions must be checked BEFORE MODE_AGENT deny gate
    File ctrlFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String ctrlSrc = new String(Files.readAllBytes(ctrlFile.toPath()), StandardCharsets.UTF_8);
    int autoplayIdx = ctrlSrc.indexOf("PERMISSION_AUTOPLAY_INAUDIBLE");
    int modeAgentIdx = ctrlSrc.indexOf("if (getControlMode() == AgentOverlayView.MODE_AGENT)");
    assertTrue("Autoplay permission check must exist", autoplayIdx > 0);
    assertTrue("MODE_AGENT check must exist", modeAgentIdx > 0);
    assertTrue("Autoplay permissions must be evaluated BEFORE MODE_AGENT deny gate", autoplayIdx < modeAgentIdx);
    assertTrue("BrowserController must expose openNewTabInContainerEager",
        ctrlSrc.contains("public TabSession openNewTabInContainerEager("));

    // B. Background unfocused interaction + bounded concurrent HTTP pool + recovery retry
    File driverFile = resolveGeckoAppFile("src/main/java/com/acid/browser/WebAutomationDriver.java");
    String driverSrc = new String(Files.readAllBytes(driverFile.toPath()), StandardCharsets.UTF_8);
    int coordStart = driverSrc.indexOf("public JSONObject clickCoordinateSync(");
    int dragEnd = driverSrc.indexOf("public JSONObject pressKeySync(");
    assertTrue(coordStart > 0 && dragEnd > coordStart);
    String coordAndDragSrc = driverSrc.substring(coordStart, dragEnd);
    assertFalse("clickCoordinateSync must not return GECKO_TAB_NOT_FOREGROUND",
        coordAndDragSrc.contains("\"GECKO_TAB_NOT_FOREGROUND\""));
    assertFalse("dragCoordinateSync must not return TAB_NOT_FOREGROUND",
        coordAndDragSrc.contains("\"TAB_NOT_FOREGROUND\""));
    assertTrue("evaluateJsSync must retry after recoverGeckoTabSession on GECKO_TAB_NOT_FOUND",
        driverSrc.contains("boolean recovered = mHost != null && mHost.recoverGeckoTabSession(preTab.id);"));

    File httpFile = resolveGeckoAppFile("src/main/java/com/acid/browser/HttpControlServer.java");
    String httpSrc = new String(Files.readAllBytes(httpFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("HttpControlServer must use bounded LinkedBlockingQueue worker pool",
        httpSrc.contains("LinkedBlockingQueue<Runnable>(WORKER_QUEUE_CAPACITY)"));

    // C. MCP speedups: skip_observe schema + smart button/link/card async poll helper
    JSONArray mcpTools = AcidSandboxTools.buildMcpToolsList();
    JSONObject mcpBrowser = null;
    for (int i = 0; i < mcpTools.length(); i++) {
      JSONObject tool = mcpTools.getJSONObject(i);
      if ("browser".equals(tool.optString("name"))) {
        mcpBrowser = tool;
      }
    }
    assertNotNull(mcpBrowser);
    JSONObject props = mcpBrowser.getJSONObject("inputSchema").getJSONObject("properties");
    assertTrue(props.has("skip_observe"));
    assertTrue(props.has("value"));
    assertTrue(props.has("script"));
    assertTrue(props.has("expression"));

    assertTrue(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(new JSONObject("{\"tag\":\"button\"}"), null));
    assertTrue(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(new JSONObject("{\"tag\":\"a\"}"), null));
    assertTrue(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(new JSONObject("{}"), null));
    assertFalse(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(
        new JSONObject("{\"tag\":\"input\",\"inputType\":\"text\"}"), null));
    assertFalse(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(
        new JSONObject("{\"tag\":\"textarea\"}"), null));
    assertTrue(WebAutomationDriver.isButtonLinkOrCardForAsyncPoll(
        new JSONObject("{\"tag\":\"input\",\"inputType\":\"submit\"}"), null));

    // D. Parameter aliases (text/value, code/script/expression) & __veilUnwrap & anti-mask/overflow bridge
    assertEquals("hello", AcidSandboxTools.optFillTextArg(new JSONObject("{\"text\":\"hello\",\"value\":\"ignored\"}")));
    assertEquals("fallback", AcidSandboxTools.optFillTextArg(new JSONObject("{\"value\":\"fallback\"}")));
    assertEquals("", AcidSandboxTools.optFillTextArg(new JSONObject("{\"text\":\"\"}")));

    assertEquals("1+1", AcidSandboxTools.optEvalCodeArg(new JSONObject("{\"code\":\"1+1\"}")));
    assertEquals("2+2", AcidSandboxTools.optEvalCodeArg(new JSONObject("{\"script\":\"2+2\"}")));
    assertEquals("3+3", AcidSandboxTools.optEvalCodeArg(new JSONObject("{\"expression\":\"3+3\"}")));

    File autoJsFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/gecko_automation.js");
    String autoJsSrc = new String(Files.readAllBytes(autoJsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("gecko_automation.js must define __veilUnwrap", autoJsSrc.contains("__veilUnwrap"));

    File bridgeFile = resolveGeckoAppFile("src/main/assets/agent_bridge.js");
    String bridgeSrc = new String(Files.readAllBytes(bridgeFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(bridgeSrc.contains("jsClickAt"));
    assertTrue(bridgeSrc.contains("jsDrag"));
    assertTrue(bridgeSrc.contains("iw-picker__content"));
    assertTrue(bridgeSrc.contains("address-container"));
    assertTrue(bridgeSrc.contains("el-select"));
    assertTrue(bridgeSrc.contains("van-field"));
    assertTrue(bridgeSrc.contains("ui-checkbox"));
  }

  @Test
  public void beta16McpKeepAliveAndAmbientGlowContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20018);

    // 1. VeilKeepAliveService combined state machine & notification strings
    VeilKeepAliveService.resetStateForTests();
    try {
      assertFalse(VeilKeepAliveService.shouldServiceRun(false, false));
      assertTrue(VeilKeepAliveService.shouldServiceRun(true, false));
      assertTrue(VeilKeepAliveService.shouldServiceRun(false, true));
      assertTrue(VeilKeepAliveService.shouldServiceRun(true, true));

      assertEquals("Veil MCP 服务运行中", VeilKeepAliveService.buildNotificationTitle(false, true));
      assertEquals(
          "本地端口 3090 · 后台多容器保活中",
          VeilKeepAliveService.buildNotificationText(false, 0, true, 3090));

      assertEquals("Veil 后台保活运行中", VeilKeepAliveService.buildNotificationTitle(true, true));
      assertEquals(
          "MCP :3090 运行中 · 4 条保活规则活跃",
          VeilKeepAliveService.buildNotificationText(true, 4, true, 3090));

      assertEquals("Veil 登录态保活运行中", VeilKeepAliveService.buildNotificationTitle(true, false));
      assertEquals(
          "正在守护 2 条站点心跳规则",
          VeilKeepAliveService.buildNotificationText(true, 2, false, 3090));
      assertEquals(
          "低功耗后台保活已就绪，点击返回浏览器",
          VeilKeepAliveService.buildNotificationText(true, 0, false, 3090));

      // Combined state transitions do not stomp on each other
      VeilKeepAliveService.syncMcpState(null, true, 3090);
      assertTrue(VeilKeepAliveService.isMcpKeepAliveActive());
      assertFalse(VeilKeepAliveService.isRuleKeepAliveActive());

      VeilKeepAliveService.syncServiceState(null, true, 2);
      assertTrue(VeilKeepAliveService.isMcpKeepAliveActive());
      assertTrue(VeilKeepAliveService.isRuleKeepAliveActive());

      VeilKeepAliveService.syncMcpState(null, false, 3090);
      assertFalse(VeilKeepAliveService.isMcpKeepAliveActive());
      assertTrue(VeilKeepAliveService.isRuleKeepAliveActive());

      VeilKeepAliveService.syncServiceState(null, false, 0);
      assertFalse(VeilKeepAliveService.isMcpKeepAliveActive());
      assertFalse(VeilKeepAliveService.isRuleKeepAliveActive());
    } finally {
      VeilKeepAliveService.resetStateForTests();
    }

    // 2. AgentOverlayView ambient edge glow state machine & zero-obstruction logic
    assertEquals(
        AgentOverlayView.GLOW_NONE,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_HUMAN, false, false, false, false));
    assertEquals(
        AgentOverlayView.GLOW_AI_FOREGROUND,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_HUMAN, false, false, true, true));
    assertEquals(
        AgentOverlayView.GLOW_AI_BACKGROUND,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_HUMAN, false, false, true, false));
    assertEquals(
        AgentOverlayView.GLOW_AI_FOREGROUND,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_AGENT, false, true, false, false));
    assertEquals(
        AgentOverlayView.GLOW_TAKEOVER,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_TAKEOVER_REQUESTED, false, true, false, false));
    assertEquals(
        AgentOverlayView.GLOW_NONE,
        AgentOverlayView.resolveDesiredGlowMode(
            AgentOverlayView.MODE_AGENT, true, true, true, true));

    // Fade-in, 1800ms linger, 350ms fade-out curve
    assertEquals(0f, AgentOverlayView.computeGlowAlpha(true, 0L, 0L, 0L, 350L, 0f), 0.01f);
    assertEquals(0.5f, AgentOverlayView.computeGlowAlpha(true, 110L, 0L, 0L, 350L, 0f), 0.01f);
    assertEquals(1.0f, AgentOverlayView.computeGlowAlpha(true, 220L, 0L, 0L, 350L, 0f), 0.01f);
    assertEquals(
        1.0f,
        AgentOverlayView.computeGlowAlpha(false, 0L, 1799L, 1800L, 350L, 1.0f),
        0.01f);
    assertEquals(
        0.5f,
        AgentOverlayView.computeGlowAlpha(false, 0L, 1975L, 1800L, 350L, 1.0f),
        0.01f);
    assertEquals(
        0.0f,
        AgentOverlayView.computeGlowAlpha(false, 0L, 2150L, 1800L, 350L, 1.0f),
        0.001f);

    // ConditionalVisualOverlay HUD visibility check
    assertFalse(
        AgentOverlayView.shouldDrawHudOverlay(
            AgentOverlayView.MODE_HUMAN, false, false, false, false, 0f, false));
    assertTrue(
        AgentOverlayView.shouldDrawHudOverlay(
            AgentOverlayView.MODE_HUMAN, false, false, true, true, 0f, false));
    assertTrue(
        AgentOverlayView.shouldDrawHudOverlay(
            AgentOverlayView.MODE_HUMAN, false, false, true, false, 0f, false));
    assertTrue(
        AgentOverlayView.shouldDrawHudOverlay(
            AgentOverlayView.MODE_HUMAN, false, false, false, false, 0.4f, false));
    assertFalse(
        AgentOverlayView.shouldDrawHudOverlay(
            AgentOverlayView.MODE_HUMAN, true, true, true, true, 1.0f, true));

    // 3. Multi-container concurrent external MCP tab targeting
    ConcurrentHashMap<Integer, AtomicInteger> tabCounts = new ConcurrentHashMap<>();
    tabCounts.put(1, new AtomicInteger(1));
    tabCounts.put(2, new AtomicInteger(1));
    assertTrue(BrowserController.isForegroundExternalAiTarget(1, tabCounts));
    assertTrue(BrowserController.isForegroundExternalAiTarget(2, tabCounts));
    assertFalse(BrowserController.isForegroundExternalAiTarget(3, tabCounts));
    tabCounts.remove(1);
    assertFalse(BrowserController.isForegroundExternalAiTarget(1, tabCounts));
    assertTrue(BrowserController.isForegroundExternalAiTarget(2, tabCounts));

    // 4. Source contracts: zero dim filter / zero blocking card / touch pass-through / wiring
    File overlayFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AgentOverlayView.java");
    String overlaySrc = new String(Files.readAllBytes(overlayFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("AgentOverlayView must remove mDimFilterPaint", overlaySrc.contains("mDimFilterPaint"));
    assertFalse("AgentOverlayView must remove mTipCardBgPaint", overlaySrc.contains("mTipCardBgPaint"));
    assertTrue("AgentOverlayView must use SweepGradient aurora glow", overlaySrc.contains("SweepGradient"));
    assertTrue("AgentOverlayView must use LinearGradient edge feathering", overlaySrc.contains("LinearGradient"));
    assertTrue("AgentOverlayView.onTouchEvent must return false", overlaySrc.contains("return false;"));

    File httpFile = resolveGeckoAppFile("src/main/java/com/acid/browser/HttpControlServer.java");
    String httpSrc = new String(Files.readAllBytes(httpFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("HttpControlServer must sync VeilKeepAliveService", httpSrc.contains("VeilKeepAliveService.syncMcpState"));

    File toolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String toolsSrc = new String(Files.readAllBytes(toolsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("AcidSandboxTools must notify onExternalAiActionStart", toolsSrc.contains("onExternalAiActionStart("));
    assertTrue("AcidSandboxTools must notify onExternalAiActionEnd", toolsSrc.contains("onExternalAiActionEnd("));

    File activityFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String activitySrc = new String(Files.readAllBytes(activityFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("BrowserActivity must request POST_NOTIFICATIONS for MCP", activitySrc.contains("POST_NOTIFICATIONS"));
    assertTrue("BrowserActivity must listen for ACTION_BROADCAST_STOP_MCP", activitySrc.contains("ACTION_BROADCAST_STOP_MCP"));
  }

  @Test
  public void beta17DualBottomMenuAndToolboxSplitContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20018);

    // 1. Verify 11 + 11 golden split, page counts (2 pages each), exact order & zero duplicates
    List<String> generalTitles = BrowserMenuSheet.getGeneralTileTitles();
    List<String> toolboxTitles = BrowserMenuSheet.getToolboxTileTitles();
    assertEquals(11, generalTitles.size());
    assertEquals(11, toolboxTitles.size());
    assertEquals(2, BrowserMenuSheet.computePageCount(generalTitles.size()));
    assertEquals(2, BrowserMenuSheet.computePageCount(toolboxTitles.size()));

    assertEquals(
        Arrays.asList(
            "日间模式", "无痕模式", "书签收藏", "历史浏览",
            "电脑模式", "下载管理", "全屏模式", "设置",
            "Acid Agent", "添加到桌面", "关于"
        ),
        generalTitles
    );
    assertEquals(
        Arrays.asList(
            "容器隔离", "代理订阅", "MCP", "防指纹",
            "广告拦截", "Cookie 与保活", "隐私与权限", "脚本管理",
            "扩展应用", "模型配置", "技能管理"
        ),
        toolboxTitles
    );

    Set<String> merged = new HashSet<>();
    merged.addAll(generalTitles);
    merged.addAll(toolboxTitles);
    assertEquals("Combined menu + toolbox tiles must have 22 unique items", 22, merged.size());

    // 2. Verify all 22 TileSpecs wire through to MenuActionListener cleanly
    final Set<String> invoked = new HashSet<>();
    BrowserMenuSheet.MenuActionListener spy = new BrowserMenuSheet.MenuActionListener() {
      @Override public void onToggleDarkMode() { invoked.add("dark"); }
      @Override public void onToggleIncognitoMode() { invoked.add("incognito"); }
      @Override public void onOpenBookmarks() { invoked.add("bookmarks"); }
      @Override public void onOpenHistory() { invoked.add("history"); }
      @Override public void onToggleDesktopMode() { invoked.add("desktop"); }
      @Override public void onOpenDownloads() { invoked.add("downloads"); }
      @Override public void onOpenAgentFloatingWindow() { invoked.add("agent"); }
      @Override public void onOpenModelProviderConfig() { invoked.add("model"); }
      @Override public void onOpenAbout() { invoked.add("about"); }
      @Override public void onOpenMcp() { invoked.add("mcp"); }
      @Override public void onOpenExtensionsHub() { invoked.add("extensions"); }
      @Override public void onOpenUserscripts() { invoked.add("userscripts"); }
      @Override public void onOpenSkills() { invoked.add("skills"); }
      @Override public void onOpenAdBlock() { invoked.add("adblock"); }
      @Override public void onOpenStealth() { invoked.add("stealth"); }
      @Override public void onOpenContainers() { invoked.add("containers"); }
      @Override public void onOpenProxySubscriptions() { invoked.add("proxy"); }
      @Override public void onOpenCookieKeepAlive() { invoked.add("cookie"); }
      @Override public void onOpenPrivacyCenter() { invoked.add("privacy"); }
      @Override public void onOpenSettings() { invoked.add("settings"); }
      @Override public void onToggleFullscreenMode() { invoked.add("fullscreen"); }
      @Override public void onAddToHomeScreen() { invoked.add("addhome"); }
    };

    List<BrowserMenuSheet.TileSpec> generalSpecs = BrowserMenuSheet.buildGeneralTiles(spy);
    List<BrowserMenuSheet.TileSpec> toolboxSpecs = BrowserMenuSheet.buildToolboxTiles(spy);
    assertEquals(11, generalSpecs.size());
    assertEquals(11, toolboxSpecs.size());
    for (BrowserMenuSheet.TileSpec spec : generalSpecs) {
      assertNotNull(spec.onTap);
      spec.onTap.run();
    }
    for (BrowserMenuSheet.TileSpec spec : toolboxSpecs) {
      assertNotNull(spec.onTap);
      spec.onTap.run();
    }
    assertEquals("All 22 menu actions must be wired", 22, invoked.size());

    // 3. Group headers, switch capsule labels & English localization
    assertEquals("菜单", BrowserMenuSheet.getGroupTitle(BrowserMenuSheet.GROUP_GENERAL));
    assertEquals("工具箱", BrowserMenuSheet.getGroupTitle(BrowserMenuSheet.GROUP_TOOLBOX));
    assertEquals("工具箱 ⇄", BrowserMenuSheet.getSwitchCapsuleText(BrowserMenuSheet.GROUP_GENERAL));
    assertEquals("菜单 ⇄", BrowserMenuSheet.getSwitchCapsuleText(BrowserMenuSheet.GROUP_TOOLBOX));

    int prevLang = AcidLocale.getLanguageIndex();
    try {
      AcidLocale.applyLanguageIndex(null, AcidSettings.LANG_EN);
      assertEquals("Menu", AcidLocale.tr("菜单"));
      assertEquals("Toolbox", AcidLocale.tr("工具箱"));
      assertEquals("Menu ⇄", AcidLocale.tr("菜单 ⇄"));
      assertEquals("Toolbox ⇄", AcidLocale.tr("工具箱 ⇄"));
      AcidLocale.applyLanguageIndex(null, AcidSettings.LANG_ZH);
      assertEquals("菜单", AcidLocale.tr("菜单"));
      assertEquals("工具箱", AcidLocale.tr("工具箱"));
    } finally {
      AcidLocale.applyLanguageIndex(null, prevLang);
    }

    // 4. Icon & BrowserActivity 6-button bottom bar + MCP dot source contracts
    assertTrue(AcidIcons.ICON_TOOLBOX > 0);
    File iconsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidIcons.java");
    String iconsSrc = new String(Files.readAllBytes(iconsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("AcidIcons must define ICON_TOOLBOX", iconsSrc.contains("ICON_TOOLBOX = 64"));
    assertTrue("AcidIcons must draw ICON_TOOLBOX path", iconsSrc.contains("case ICON_TOOLBOX:"));

    File activityFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String activitySrc = new String(Files.readAllBytes(activityFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("BrowserActivity must declare mBtnToolbox", activitySrc.contains("private LinearLayout mBtnToolbox;"));
    assertTrue("BrowserActivity must use AcidIcons.ICON_TOOLBOX", activitySrc.contains("AcidIcons.ICON_TOOLBOX"));
    assertFalse("BrowserActivity must NOT declare mToolboxMcpDot", activitySrc.contains("mToolboxMcpDot"));
    assertFalse("BrowserActivity must NOT render updateToolboxMcpDot", activitySrc.contains("updateToolboxMcpDot"));
    assertTrue("BrowserActivity must wire GROUP_TOOLBOX", activitySrc.contains("BrowserMenuSheet.GROUP_TOOLBOX"));
    assertTrue("BrowserActivity must wire GROUP_GENERAL", activitySrc.contains("BrowserMenuSheet.GROUP_GENERAL"));
    assertTrue("BrowserActivity must set accessibility descriptions",
        activitySrc.contains("mBtnToolbox.setContentDescription(")
            && activitySrc.contains("mBtnMenu.setContentDescription("));
  }

  @Test
  public void beta18PromptSafetyPwaBallAndPinnedTabContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20019);

    // 1. VeilGeckoPromptHelper: PromptLatch prevents double confirm/dismiss on OnDismissListener
    VeilGeckoPromptHelper.PromptLatch<String> confirmLatch = new VeilGeckoPromptHelper.PromptLatch<>();
    final AtomicInteger confirmCalls = new AtomicInteger(0);
    final AtomicInteger dismissCalls = new AtomicInteger(0);
    String confirmed = confirmLatch.completeOnce(
        () -> {
          confirmCalls.incrementAndGet();
          return "confirmed";
        },
        () -> {
          dismissCalls.incrementAndGet();
          return "dismissed";
        });
    assertEquals("confirmed", confirmed);
    assertTrue(confirmLatch.isCompleted());
    // Simulated AlertDialog OnDismissListener firing after button onClick
    String afterDismiss = confirmLatch.dismissIfPending(
        () -> {
          dismissCalls.incrementAndGet();
          return "dismissed";
        });
    assertNull(afterDismiss);
    assertEquals(1, confirmCalls.get());
    assertEquals("dismiss() must NOT be called after prompt already confirmed", 0, dismissCalls.get());

    // Cancel followed by OnDismissListener invokes dismiss exactly once
    VeilGeckoPromptHelper.PromptLatch<String> cancelLatch = new VeilGeckoPromptHelper.PromptLatch<>();
    final AtomicInteger cancelDismissCalls = new AtomicInteger(0);
    assertEquals("dismissed", cancelLatch.dismissIfPending(
        () -> {
          cancelDismissCalls.incrementAndGet();
          return "dismissed";
        }));
    assertNull(cancelLatch.dismissIfPending(
        () -> {
          cancelDismissCalls.incrementAndGet();
          return "dismissed";
        }));
    assertEquals(1, cancelDismissCalls.get());

    // Primary failure falls back to dismiss once
    VeilGeckoPromptHelper.PromptLatch<String> fallbackLatch = new VeilGeckoPromptHelper.PromptLatch<>();
    final AtomicInteger fallbackDismissCalls = new AtomicInteger(0);
    assertEquals("fallback-dismiss", fallbackLatch.completeOnce(
        () -> {
          throw new IllegalStateException("simulated confirm error");
        },
        () -> {
          fallbackDismissCalls.incrementAndGet();
          return "fallback-dismiss";
        }));
    assertEquals(1, fallbackDismissCalls.get());

    // Concurrent completion race completes exactly once
    final VeilGeckoPromptHelper.PromptLatch<String> raceLatch = new VeilGeckoPromptHelper.PromptLatch<>();
    final AtomicInteger totalCompletions = new AtomicInteger(0);
    final CountDownLatch startGate = new CountDownLatch(1);
    final CountDownLatch doneGate = new CountDownLatch(2);
    new Thread(() -> {
      try {
        startGate.await();
        String r = raceLatch.completeOnce(
            () -> {
              totalCompletions.incrementAndGet();
              return "t1";
            },
            null);
        if (r != null) assertEquals("t1", r);
      } catch (InterruptedException ignored) {
      } finally {
        doneGate.countDown();
      }
    }).start();
    new Thread(() -> {
      try {
        startGate.await();
        raceLatch.dismissIfPending(
            () -> {
              totalCompletions.incrementAndGet();
              return "t2";
            });
      } catch (InterruptedException ignored) {
      } finally {
        doneGate.countDown();
      }
    }).start();
    startGate.countDown();
    assertTrue(doneGate.await(5, TimeUnit.SECONDS));
    assertEquals(1, totalCompletions.get());

    // Choice label null safety
    assertEquals("", VeilGeckoPromptHelper.safeChoiceLabel(null));
    assertEquals("选项A", VeilGeckoPromptHelper.safeChoiceLabel("选项A"));
    String[] nullChoiceLabels = VeilGeckoPromptHelper.buildChoiceLabels(
        Collections.singletonList(
            (org.mozilla.geckoview.GeckoSession.PromptDelegate.ChoicePrompt.Choice) null));
    assertEquals(1, nullChoiceLabels.length);
    assertEquals("", nullChoiceLabels[0]);
    assertEquals(0, VeilGeckoPromptHelper.buildChoiceLabels(Collections.emptyList()).length);
    assertEquals(0, VeilGeckoPromptHelper.buildChoiceLabels(null).length);

    File promptHelperFile =
        resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoPromptHelper.java");
    String promptSrc = new String(Files.readAllBytes(promptHelperFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("Must guard dialog callbacks via dismissPromptIfPending",
        promptSrc.contains("dismissPromptIfPending(entry)"));
    assertTrue("Must run dialog construction on main thread",
        promptSrc.contains("runOnMainThread("));
    assertFalse("Must not eagerly evaluate entry.prompt.dismiss() in completePrompt",
        promptSrc.contains("completePrompt(entry, entry.prompt.dismiss())"));

    File menuSheetFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserMenuSheet.java");
    String menuSheetSrc = new String(Files.readAllBytes(menuSheetFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("Menu tile click must catch Throwable", menuSheetSrc.contains("catch (Throwable t)"));
    assertTrue("Menu tile click must record crash log", menuSheetSrc.contains("recordNonFatalCrash("));

    File controllerFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String controllerSrc = new String(Files.readAllBytes(controllerFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("applyDarkModeToSettings must null-guard WebView",
        controllerSrc.contains("private void applyDarkModeToSettings(WebView wv, boolean dark) {\n        if (wv == null) return;"));

    // 2. PWA floating button drag/snap/dim & smart menu positioning contracts
    assertEquals(0.68f, BrowserActivity.PWA_DEFAULT_Y_RATIO, 0.001f);
    assertEquals(0.88f, BrowserActivity.PWA_ALPHA_ACTIVE, 0.001f);
    assertEquals(0.38f, BrowserActivity.PWA_ALPHA_IDLE, 0.001f);
    assertEquals(2500L, BrowserActivity.PWA_IDLE_DIM_DELAY_MS);

    assertEquals(BrowserActivity.PWA_MIN_Y_RATIO, BrowserActivity.clampPwaYRatio(0.01f), 0.001f);
    assertEquals(BrowserActivity.PWA_MAX_Y_RATIO, BrowserActivity.clampPwaYRatio(0.99f), 0.001f);
    assertEquals(BrowserActivity.PWA_DEFAULT_Y_RATIO, BrowserActivity.clampPwaYRatio(Float.NaN), 0.001f);

    // Default right mid-lower (~68%) position
    BrowserActivity.PwaPillPosition defaultPos = BrowserActivity.resolvePwaPillCoordinates(
        1080, 2400, 108, 84, BrowserActivity.PWA_EDGE_RIGHT, BrowserActivity.PWA_DEFAULT_Y_RATIO, 30
    );
    assertEquals(BrowserActivity.PWA_EDGE_RIGHT, defaultPos.edgeSide);
    assertEquals(1080 - 108 - 30, defaultPos.x, 0.5f);
    assertEquals(2400 * 0.68f - 42f, defaultPos.y, 1.0f);

    // Drag to left side snaps to left edge and clamps yRatio
    BrowserActivity.PwaPillPosition leftSnap = BrowserActivity.computePwaPillSnapPosition(
        1080, 2400, 108, 84, 220f, 100f, 30
    );
    assertEquals(BrowserActivity.PWA_EDGE_LEFT, leftSnap.edgeSide);
    assertEquals(BrowserActivity.PWA_MIN_Y_RATIO, leftSnap.yRatio, 0.001f);
    assertEquals(30f, leftSnap.x, 0.5f);

    // Drag to right side lower snaps to right edge
    BrowserActivity.PwaPillPosition rightSnap = BrowserActivity.computePwaPillSnapPosition(
        1080, 2400, 108, 84, 800f, 2350f, 30
    );
    assertEquals(BrowserActivity.PWA_EDGE_RIGHT, rightSnap.edgeSide);
    assertEquals(BrowserActivity.PWA_MAX_Y_RATIO, rightSnap.yRatio, 0.001f);
    assertEquals(1080 - 108 - 30, rightSnap.x, 0.5f);

    // Menu card opens above pill when pill is at default mid-lower right, clamped inside screen
    BrowserActivity.PwaMenuCardPosition cardAbove = BrowserActivity.computePwaMenuCardPosition(
        1080, 2400, defaultPos.x, defaultPos.y, 108, 84, 520, 480, BrowserActivity.PWA_EDGE_RIGHT, 30, 24
    );
    assertTrue("Menu card should open above lower-half pill", cardAbove.openAbove);
    assertTrue(cardAbove.y + 480 <= defaultPos.y);
    assertTrue(cardAbove.x >= 30f && cardAbove.x + 520 <= 1050f);

    // Menu card opens below pill when pill is at upper-left
    BrowserActivity.PwaMenuCardPosition cardBelow = BrowserActivity.computePwaMenuCardPosition(
        1080, 2400, leftSnap.x, leftSnap.y, 108, 84, 520, 480, BrowserActivity.PWA_EDGE_LEFT, 30, 24
    );
    assertFalse("Menu card should open below upper-half pill", cardBelow.openAbove);
    assertTrue(cardBelow.y >= leftSnap.y + 84);
    assertEquals(30f, cardBelow.x, 0.5f);

    // 3. Container strip pinned-tab one-click switching & close cleanup
    BrowserController.TabSession tDefault = new BrowserController.TabSession(1, null, "default");
    tDefault.url = "https://news.ycombinator.com";
    BrowserController.TabSession tWork1 = new BrowserController.TabSession(2, null, "work");
    tWork1.url = "https://mail.google.com";
    BrowserController.TabSession tWork2 = new BrowserController.TabSession(3, null, "work");
    tWork2.url = "https://docs.google.com";
    List<BrowserController.TabSession> tabList = Arrays.asList(tDefault, tWork1, tWork2);

    Map<String, Integer> pinnedMap = new LinkedHashMap<>();
    pinnedMap.put("work", 2);

    assertNotNull(BrowserController.resolveValidPinnedTab(tabList, "work", pinnedMap));
    assertEquals(2, BrowserController.resolveValidPinnedTab(tabList, "work", pinnedMap).id);
    assertNull(BrowserController.resolveValidPinnedTab(tabList, "default", pinnedMap));

    // Clicking "work" from "default" switches directly to pinned tab #2
    BrowserController.ContainerCapsuleClickPlan pinPlan = BrowserController.resolveContainerCapsuleClickPlan(
        tabList, tDefault, "work", "news.ycombinator.com", "about:blank", pinnedMap
    );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB, pinPlan.action);
    assertEquals(2, pinPlan.targetTabId);

    // Clicking "work" when already on pinned tab #2 does nothing (ALREADY_ACTIVE)
    BrowserController.ContainerCapsuleClickPlan alreadyPinnedPlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            tabList, tWork1, "work", "mail.google.com", "about:blank", pinnedMap
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.ALREADY_ACTIVE, alreadyPinnedPlan.action);
    assertEquals(2, alreadyPinnedPlan.targetTabId);

    // Clicking "work" while on unpinned tab #3 in "work" switches directly to pinned tab #2
    BrowserController.ContainerCapsuleClickPlan switchWithinSameContainer =
        BrowserController.resolveContainerCapsuleClickPlan(
            tabList, tWork2, "work", "docs.google.com", "about:blank", pinnedMap
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB,
        switchWithinSameContainer.action);
    assertEquals(2, switchWithinSameContainer.targetTabId);

    // Closing pinned tab #2 removes the pin and falls back to smart switch logic
    assertTrue(BrowserController.removePinnedTabById(pinnedMap, 2));
    assertFalse(BrowserController.removePinnedTabById(pinnedMap, 2));
    assertTrue(pinnedMap.isEmpty());
    List<BrowserController.TabSession> remainingTabs = Arrays.asList(tDefault, tWork2);
    BrowserController.ContainerCapsuleClickPlan fallbackPlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            remainingTabs, tDefault, "work", "news.ycombinator.com", "about:blank", pinnedMap
        );
    assertEquals(
        BrowserController.ContainerCapsuleClickPlan.Action.OPEN_CURRENT_PAGE_IN_CONTAINER,
        fallbackPlan.action);

    assertEquals(1, BrowserController.filterTabsInContainer(remainingTabs, "work").size());
    assertEquals("工作 · P · 📌",
        BrowserActivity.formatAccountStripCapsuleLabel("工作", true, true, true, false));
    assertEquals("默认 · 📌 •",
        BrowserActivity.formatAccountStripCapsuleLabel("默认", false, true, false, true));

    File activityFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String activitySrc = new String(Files.readAllBytes(activityFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("BrowserActivity must include temporary hide floating button option",
        activitySrc.contains("隐藏悬浮球"));
    assertTrue("BrowserActivity must restore hidden PWA pill on Back",
        activitySrc.contains("mPwaPillTemporarilyHidden"));
    assertTrue("BrowserActivity must show pinned tab picker dialog on capsule long press",
        activitySrc.contains("showContainerPinnedTabDialog("));
  }

  @Test
  public void beta19PersistentPinnedTabAndCleanToolboxIconContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20020);

    // 1. BrowserDataStore persistence for PREF_CONTAINER_PINNED_TARGETS
    final Map<String, Object> memStore = new LinkedHashMap<>();
    android.content.SharedPreferences memPrefs = new android.content.SharedPreferences() {
      @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(memStore); }
      @Override public String getString(String key, String defValue) {
        Object v = memStore.get(key);
        return v instanceof String ? (String) v : defValue;
      }
      @SuppressWarnings("unchecked")
      @Override public Set<String> getStringSet(String key, Set<String> defValues) {
        Object v = memStore.get(key);
        return v instanceof Set ? (Set<String>) v : defValues;
      }
      @Override public int getInt(String key, int defValue) {
        Object v = memStore.get(key);
        return v instanceof Integer ? (Integer) v : defValue;
      }
      @Override public long getLong(String key, long defValue) {
        Object v = memStore.get(key);
        return v instanceof Long ? (Long) v : defValue;
      }
      @Override public float getFloat(String key, float defValue) {
        Object v = memStore.get(key);
        return v instanceof Float ? (Float) v : defValue;
      }
      @Override public boolean getBoolean(String key, boolean defValue) {
        Object v = memStore.get(key);
        return v instanceof Boolean ? (Boolean) v : defValue;
      }
      @Override public boolean contains(String key) { return memStore.containsKey(key); }
      @Override public Editor edit() {
        return new Editor() {
          private final Map<String, Object> pending = new LinkedHashMap<>();
          private final Set<String> removals = new HashSet<>();
          private boolean clearAll = false;
          @Override public Editor putString(String key, String value) { pending.put(key, value); return this; }
          @Override public Editor putStringSet(String key, Set<String> values) { pending.put(key, values); return this; }
          @Override public Editor putInt(String key, int value) { pending.put(key, value); return this; }
          @Override public Editor putLong(String key, long value) { pending.put(key, value); return this; }
          @Override public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
          @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
          @Override public Editor remove(String key) { removals.add(key); return this; }
          @Override public Editor clear() { clearAll = true; return this; }
          @Override public boolean commit() { apply(); return true; }
          @Override public void apply() {
            if (clearAll) memStore.clear();
            for (String r : removals) memStore.remove(r);
            memStore.putAll(pending);
          }
        };
      }
      @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
      @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    };

    BrowserDataStore store = BrowserDataStore.createInMemoryForTest(memPrefs);
    assertEquals("", store.getContainerPinnedTargetsJson());

    Map<String, BrowserController.PinnedTabTarget> originalTargets = new LinkedHashMap<>();
    originalTargets.put("work", new BrowserController.PinnedTabTarget("https://mail.google.com/mail/u/0/", "Work Mail"));
    originalTargets.put("shop", new BrowserController.PinnedTabTarget("https://www.amazon.com/gp/cart", "Cart"));
    originalTargets.put("invalid_blank", new BrowserController.PinnedTabTarget("about:blank", "Blank"));
    originalTargets.put("invalid_js", new BrowserController.PinnedTabTarget("javascript:alert(1)", "XSS"));

    String serialized = BrowserController.serializePinnedTargetsJson(originalTargets);
    store.saveContainerPinnedTargetsJson(serialized);
    assertTrue(memStore.containsKey(BrowserDataStore.PREF_CONTAINER_PINNED_TARGETS));

    // Simulate process restart reading from persisted storage
    BrowserDataStore reopenedStore = BrowserDataStore.createInMemoryForTest(memPrefs);
    Map<String, BrowserController.PinnedTabTarget> restoredTargets =
        BrowserController.parsePinnedTargetsJson(reopenedStore.getContainerPinnedTargetsJson());
    assertEquals(2, restoredTargets.size());
    assertEquals("https://mail.google.com/mail/u/0/", restoredTargets.get("work").url);
    assertEquals("Work Mail", restoredTargets.get("work").title);
    assertEquals("https://www.amazon.com/gp/cart", restoredTargets.get("shop").url);
    assertNull(restoredTargets.get("invalid_blank"));
    assertNull(restoredTargets.get("invalid_js"));

    // Corrupt entry tolerance: one invalid entry must not break valid entries
    Map<String, BrowserController.PinnedTabTarget> recovered = BrowserController.parsePinnedTargetsJson(
        "{\"work\":{\"url\":\"https://mail.google.com\",\"title\":\"Mail\"},\"bad\":\"not-an-object\",\"empty\":{\"url\":\"\"}}"
    );
    assertEquals(1, recovered.size());
    assertEquals("https://mail.google.com", recovered.get("work").url);

    // 2. Startup rebind from persisted targets (exact URL, normalized URL, same host)
    BrowserController.TabSession tDefault = new BrowserController.TabSession(10, null, "default");
    tDefault.url = "file:///data/user/0/com.ziro.veil.gecko/files/homepage/index.html";
    BrowserController.TabSession tWorkNormalized = new BrowserController.TabSession(11, null, "work");
    tWorkNormalized.url = "https://mail.google.com/mail/u/0#inbox"; // trailing slash & fragment difference
    BrowserController.TabSession tSocialHost = new BrowserController.TabSession(12, null, "social");
    tSocialHost.url = "https://x.com/notifications";

    Map<String, BrowserController.PinnedTabTarget> targetsForRebind = new LinkedHashMap<>();
    targetsForRebind.put("work", new BrowserController.PinnedTabTarget("https://mail.google.com/mail/u/0/", "Work Mail"));
    targetsForRebind.put("social", new BrowserController.PinnedTabTarget("https://x.com/home", "X Home"));
    targetsForRebind.put("shop", new BrowserController.PinnedTabTarget("https://www.amazon.com/gp/cart", "Cart"));

    Map<String, Integer> livePinnedIds = new LinkedHashMap<>();
    BrowserController.rebindPinnedTabsFromPersistedTargets(
        Arrays.asList(tDefault, tWorkNormalized, tSocialHost),
        targetsForRebind,
        livePinnedIds
    );
    assertEquals(Integer.valueOf(11), livePinnedIds.get("work"));
    assertEquals(Integer.valueOf(12), livePinnedIds.get("social"));
    assertNull(livePinnedIds.get("shop"));
    // Persisted target for "shop" MUST remain intact even when no matching tab is open!
    assertTrue(targetsForRebind.containsKey("shop"));
    assertEquals("https://www.amazon.com/gp/cart", targetsForRebind.get("shop").url);

    // 3. Capsule click plan prioritizes live tab -> persisted URL match -> OPEN_PINNED_URL_NEW_TAB -> fallback
    List<BrowserController.TabSession> startupTabs = Arrays.asList(tDefault, tWorkNormalized);
    // Priority 1: live bound pinned tab
    BrowserController.ContainerCapsuleClickPlan livePlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            startupTabs, tDefault, "work", "", "file:///home", livePinnedIds, targetsForRebind
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB, livePlan.action);
    assertEquals(11, livePlan.targetTabId);

    // Priority 2a: live ID missing (e.g. tab closed or unbound), persisted target matches an open tab
    Map<String, Integer> emptyLiveIds = new LinkedHashMap<>();
    BrowserController.ContainerCapsuleClickPlan urlMatchPlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            startupTabs, tDefault, "work", "", "file:///home", emptyLiveIds, targetsForRebind
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.SWITCH_PINNED_TAB, urlMatchPlan.action);
    assertEquals(11, urlMatchPlan.targetTabId);

    // Priority 2b: live ID missing AND no open tab in "shop" container -> OPEN_PINNED_URL_NEW_TAB
    BrowserController.ContainerCapsuleClickPlan openNewPinnedPlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            startupTabs, tDefault, "shop", "news.ycombinator.com", "file:///home", emptyLiveIds, targetsForRebind
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.OPEN_PINNED_URL_NEW_TAB,
        openNewPinnedPlan.action);
    assertEquals(-1, openNewPinnedPlan.targetTabId);
    assertEquals("https://www.amazon.com/gp/cart", openNewPinnedPlan.targetUrl);

    // Priority 3: after unpin (removed from both maps), falls back to standard smart switch
    targetsForRebind.remove("shop");
    BrowserController.ContainerCapsuleClickPlan afterUnpinPlan =
        BrowserController.resolveContainerCapsuleClickPlan(
            startupTabs, tDefault, "shop", "", "file:///home", emptyLiveIds, targetsForRebind
        );
    assertEquals(BrowserController.ContainerCapsuleClickPlan.Action.OPEN_CONTAINER_HOME,
        afterUnpinPlan.action);

    // 4. Source contracts: destroy/closeTab preserve persisted targets; toolbox green dot completely removed
    File controllerFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String controllerSrc = new String(Files.readAllBytes(controllerFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("BrowserController must load persisted pinned targets",
        controllerSrc.contains("loadPersistedPinnedTargets()"));
    assertTrue("BrowserController must rebind pinned tabs after initInitialTabs",
        controllerSrc.contains("rebindPinnedTabsFromPersistedTargets()"));
    assertTrue("BrowserController must sync pinned target on location/title changes",
        controllerSrc.contains("syncPinnedTargetIfTabBound(tab)"));
    assertTrue("BrowserController must persist pinned target on pinTabForContainer",
        controllerSrc.contains("savePersistedPinnedTargets()"));

    int destroyIdx = controllerSrc.indexOf("public void destroy()");
    assertTrue(destroyIdx > 0);
    String destroyBody = controllerSrc.substring(destroyIdx);
    assertTrue(destroyBody.contains("mContainerPinnedTabIds.clear()"));
    assertFalse("destroy() must NEVER clear persisted mContainerPinnedTargets",
        destroyBody.contains("mContainerPinnedTargets.clear()"));

    File activityFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String activitySrc = new String(Files.readAllBytes(activityFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("BrowserActivity must completely remove mToolboxMcpDot",
        activitySrc.contains("mToolboxMcpDot"));
    assertFalse("BrowserActivity must completely remove updateToolboxMcpDot",
        activitySrc.contains("updateToolboxMcpDot"));
    assertTrue("BrowserActivity must still highlight MCP card inside toolbox sheet",
        activitySrc.contains("mHttpServer != null && mHttpServer.isRunning()"));
    assertTrue("BrowserActivity must open persisted pinned target URL on capsule tap",
        activitySrc.contains("case OPEN_PINNED_URL_NEW_TAB:"));
    assertTrue("BrowserActivity must display persisted pinned target in long-press dialog",
        activitySrc.contains("getPinnedTargetForContainer(target.id)"));
  }

  @Test
  public void beta20AntiSelectionPopupAndMainThreadTabCreationContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20021);

    // 1. AI/MCP selection floating toolbar suppression matrix
    assertTrue("AI active + non-editable target must suppress selection popup",
        BrowserController.shouldSuppressSelectionActionBar(true, false));
    assertFalse("AI active + editable target must allow selection popup",
        BrowserController.shouldSuppressSelectionActionBar(true, true));
    assertFalse("Human manual long-press on non-editable text must be allowed",
        BrowserController.shouldSuppressSelectionActionBar(false, false));
    assertFalse("Human manual long-press on editable text must be allowed",
        BrowserController.shouldSuppressSelectionActionBar(false, true));
    assertEquals(1200L, BrowserController.AI_CLICK_SELECTION_SUPPRESS_WINDOW_MS);

    // 2. Crisp hardware tap duration & editable target classification
    assertTrue("Hardware tap duration must be crisp (1..50ms), well below Android longPressTimeout",
        WebAutomationDriver.HARDWARE_TAP_DURATION_MS >= 1L
            && WebAutomationDriver.HARDWARE_TAP_DURATION_MS <= 50L);

    assertTrue(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "textarea")));
    assertTrue(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "input").put("inputType", "text")));
    assertFalse(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "input").put("inputType", "radio")));
    assertFalse(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "input").put("inputType", "checkbox")));
    assertFalse(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "label")));
    assertFalse(WebAutomationDriver.isEditableTargetForSelection(
        new JSONObject().put("tag", "div")));

    // 3. Blank zombie tab predicate & container tab reuse priority
    assertTrue(BrowserController.isBlankTabUrl(null));
    assertTrue(BrowserController.isBlankTabUrl(""));
    assertTrue(BrowserController.isBlankTabUrl("  "));
    assertTrue(BrowserController.isBlankTabUrl("about:blank"));
    assertTrue(BrowserController.isBlankTabUrl("ABOUT:BLANK"));
    assertFalse(BrowserController.isBlankTabUrl("https://powercx.com/survey/123"));

    BrowserController.TabSession tActive = new BrowserController.TabSession(1, null, "default");
    tActive.url = "about:blank";
    BrowserController.TabSession tZombie = new BrowserController.TabSession(2, null, "c3");
    tZombie.url = "about:blank";
    tZombie.lastActiveAt = 100L;
    BrowserController.TabSession tLoadingBlank = new BrowserController.TabSession(3, null, "c3");
    tLoadingBlank.url = "";
    tLoadingBlank.isLoading = true;
    BrowserController.TabSession tRealWork = new BrowserController.TabSession(4, null, "c3");
    tRealWork.url = "https://survey.example.com/q/1";
    tRealWork.lastActiveAt = 200L;

    assertFalse("Sole tab must never be marked zombie",
        BrowserController.isBlankZombieTabCandidate(tZombie, 99, -1, 1));
    assertFalse("Active tab must be protected",
        BrowserController.isBlankZombieTabCandidate(tActive, 1, -1, 4));
    assertFalse("Agent-bound tab must be protected",
        BrowserController.isBlankZombieTabCandidate(tZombie, 1, 2, 4));
    assertFalse("Currently loading tab must be protected",
        BrowserController.isBlankZombieTabCandidate(tLoadingBlank, 1, -1, 4));
    assertFalse("Real URL tab is not a blank zombie",
        BrowserController.isBlankZombieTabCandidate(tRealWork, 1, -1, 4));
    assertTrue("Background non-loading blank tab must be flagged as zombie",
        BrowserController.isBlankZombieTabCandidate(tZombie, 1, -1, 4));

    List<BrowserController.TabSession> reusePool = Arrays.asList(tActive, tZombie, tRealWork);
    Map<String, Integer> pinned = new LinkedHashMap<>();
    assertEquals(4, BrowserController.findReusableTabInContainer(
        reusePool, tActive, "c3", -1, pinned).id);
    assertEquals(1, BrowserController.findReusableTabInContainer(
        reusePool, tActive, "default", -1, pinned).id);
    pinned.put("c3", 2);
    assertEquals(2, BrowserController.findReusableTabInContainer(
        reusePool, tActive, "c3", -1, pinned).id);
    assertNull(BrowserController.findReusableTabInContainer(
        reusePool, tActive, "c99", -1, pinned));

    // 4. Source safety contracts: zero off-main-thread geckoSession.isOpen(), SelectionActionDelegate, & JS cleanup
    File sandboxToolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String sandboxToolsSrc = new String(Files.readAllBytes(sandboxToolsFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("AcidSandboxTools must never call geckoSession.isOpen() on background thread",
        sandboxToolsSrc.contains("geckoSession.isOpen()"));
    assertTrue("AcidSandboxTools must use main-thread-safe isGeckoSessionOpenSync",
        sandboxToolsSrc.contains("isGeckoSessionOpenSync("));
    assertTrue("AcidSandboxTools must support cleanup_blanks tab_action",
        sandboxToolsSrc.contains("cleanup_blanks"));
    assertTrue("AcidSandboxTools must support reuse_existing on tabs(new)",
        sandboxToolsSrc.contains("reuse_existing"));

    File driverFile = resolveGeckoAppFile("src/main/java/com/acid/browser/WebAutomationDriver.java");
    String driverSrc = new String(Files.readAllBytes(driverFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("WebAutomationDriver must never call geckoSession.isOpen() on background thread",
        driverSrc.contains("geckoSession.isOpen()"));
    assertTrue("WebAutomationDriver must use ToolType finger for crisp hardware tap",
        driverSrc.contains("MotionEvent.TOOL_TYPE_FINGER"));
    assertTrue("WebAutomationDriver must notify AI click timestamp for selection suppression",
        driverSrc.contains("notifyAiSyntheticClick()"));

    File controllerFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String controllerSrc = new String(Files.readAllBytes(controllerFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("BrowserController must attach SelectionActionDelegate to GeckoSession",
        controllerSrc.contains("session.setSelectionActionDelegate(getOrCreateGeckoSelectionActionDelegate())"));
    assertTrue("BrowserController must marshal openNewTabInContainerEager to main thread",
        controllerSrc.contains("openNewTabInContainerEagerOnMain("));
    assertTrue("BrowserController must rollback failed tab creation",
        controllerSrc.contains("rollbackFailedTabCreation("));

    File bridgeFile = resolveGeckoAppFile("src/main/assets/agent_bridge.js");
    String bridgeSrc = new String(Files.readAllBytes(bridgeFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("agent_bridge.js must implement clearAccidentalSelection",
        bridgeSrc.contains("clearAccidentalSelection"));
    assertTrue("agent_bridge.js must invoke sel.removeAllRanges()",
        bridgeSrc.contains("sel.removeAllRanges()"));

    File geckoAutoFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/gecko_automation.js");
    String geckoAutoSrc = new String(Files.readAllBytes(geckoAutoFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("gecko_automation.js must also clear accidental selection on click",
        geckoAutoSrc.contains("sel.removeAllRanges()"));
  }

  @Test
  public void beta21NativeMcpRelayClientAndKeepAliveContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20022);

    // 1. BrowserDataStore persistence & secret isolation (never exported to settings.json)
    final Map<String, Object> memStore = new LinkedHashMap<>();
    android.content.SharedPreferences memPrefs = new android.content.SharedPreferences() {
      @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(memStore); }
      @Override public String getString(String key, String defValue) {
        Object v = memStore.get(key);
        return v instanceof String ? (String) v : defValue;
      }
      @SuppressWarnings("unchecked")
      @Override public Set<String> getStringSet(String key, Set<String> defValues) {
        Object v = memStore.get(key);
        return v instanceof Set ? (Set<String>) v : defValues;
      }
      @Override public int getInt(String key, int defValue) {
        Object v = memStore.get(key);
        return v instanceof Integer ? (Integer) v : defValue;
      }
      @Override public long getLong(String key, long defValue) {
        Object v = memStore.get(key);
        return v instanceof Long ? (Long) v : defValue;
      }
      @Override public float getFloat(String key, float defValue) {
        Object v = memStore.get(key);
        return v instanceof Float ? (Float) v : defValue;
      }
      @Override public boolean getBoolean(String key, boolean defValue) {
        Object v = memStore.get(key);
        return v instanceof Boolean ? (Boolean) v : defValue;
      }
      @Override public boolean contains(String key) { return memStore.containsKey(key); }
      @Override public Editor edit() {
        return new Editor() {
          private final Map<String, Object> pending = new LinkedHashMap<>();
          private final Set<String> removals = new HashSet<>();
          private boolean clearAll = false;
          @Override public Editor putString(String key, String value) { pending.put(key, value); return this; }
          @Override public Editor putStringSet(String key, Set<String> values) { pending.put(key, values); return this; }
          @Override public Editor putInt(String key, int value) { pending.put(key, value); return this; }
          @Override public Editor putLong(String key, long value) { pending.put(key, value); return this; }
          @Override public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
          @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
          @Override public Editor remove(String key) { removals.add(key); return this; }
          @Override public Editor clear() { clearAll = true; return this; }
          @Override public boolean commit() { apply(); return true; }
          @Override public void apply() {
            if (clearAll) memStore.clear();
            for (String r : removals) memStore.remove(r);
            memStore.putAll(pending);
          }
        };
      }
      @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
      @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    };

    BrowserDataStore store = BrowserDataStore.createInMemoryForTest(memPrefs);
    assertFalse(store.isMcpRelayEnabled());
    assertEquals("", store.getMcpRelayUrl());
    assertEquals("", store.getMcpRelayToken());
    assertEquals("auto", store.getMcpRelayProxyMode());
    assertEquals("", store.getMcpRelayProxyUrl());

    store.setMcpRelayEnabled(true);
    store.setMcpRelayUrl("wss://relay.example.com/_veil_mcp_agent");
    store.setMcpRelayToken("secret-token-sample");
    store.setMcpRelayProxyMode("CUSTOM");
    store.setMcpRelayProxyUrl("http://127.0.0.1:7890");

    assertTrue(store.isMcpRelayEnabled());
    assertEquals("wss://relay.example.com/_veil_mcp_agent", store.getMcpRelayUrl());
    assertEquals("secret-token-sample", store.getMcpRelayToken());
    assertEquals("custom", store.getMcpRelayProxyMode());
    assertEquals("http://127.0.0.1:7890", store.getMcpRelayProxyUrl());

    store.setMcpRelayProxyMode("unknown_mode");
    assertEquals("auto", store.getMcpRelayProxyMode());

    String exportedJson = store.exportToJson().toString();
    assertFalse("exportToJson must never leak relay token", exportedJson.contains("secret-token-sample"));
    assertFalse("exportToJson must never leak relay url", exportedJson.contains("relay.example.com"));

    // 2. RFC6455 frame encode/decode round-trip (<126, 5000 bytes, 70000 bytes, PING/PONG)
    byte[] shortData = "hello-veil-relay".getBytes(StandardCharsets.UTF_8);
    byte[] shortFrame = VeilMcpRelayClient.encodeClientFrame(0x1, shortData);
    assertTrue("Client frame must set MASK bit", (shortFrame[1] & 0x80) != 0);
    VeilMcpRelayClient.WsFrame shortDecoded = VeilMcpRelayClient.readFrame(
        new ByteArrayInputStream(shortFrame), VeilMcpRelayClient.MAX_WS_FRAME_BYTES);
    assertTrue(shortDecoded.fin);
    assertEquals(0x1, shortDecoded.opcode);
    assertTrue(shortDecoded.masked);
    assertEquals("hello-veil-relay", new String(shortDecoded.payload, StandardCharsets.UTF_8));

    byte[] medData = new byte[5000];
    for (int i = 0; i < medData.length; i++) medData[i] = (byte) ('A' + (i % 26));
    byte[] medFrame = VeilMcpRelayClient.encodeClientFrame(0x1, medData);
    assertEquals(126, medFrame[1] & 0x7F);
    VeilMcpRelayClient.WsFrame medDecoded = VeilMcpRelayClient.readFrame(
        new ByteArrayInputStream(medFrame), VeilMcpRelayClient.MAX_WS_FRAME_BYTES);
    assertTrue(Arrays.equals(medData, medDecoded.payload));

    byte[] bigData = new byte[70_000];
    for (int i = 0; i < bigData.length; i++) bigData[i] = (byte) (i & 0xFF);
    byte[] bigFrame = VeilMcpRelayClient.encodeClientFrame(0x2, bigData);
    assertEquals(127, bigFrame[1] & 0x7F);
    VeilMcpRelayClient.WsFrame bigDecoded = VeilMcpRelayClient.readFrame(
        new ByteArrayInputStream(bigFrame), VeilMcpRelayClient.MAX_WS_FRAME_BYTES);
    assertEquals(0x2, bigDecoded.opcode);
    assertTrue(Arrays.equals(bigData, bigDecoded.payload));

    byte[] pingFrame = VeilMcpRelayClient.encodeClientFrame(0x9, "hb".getBytes(StandardCharsets.UTF_8));
    VeilMcpRelayClient.WsFrame pingDecoded = VeilMcpRelayClient.readFrame(
        new ByteArrayInputStream(pingFrame), VeilMcpRelayClient.MAX_WS_FRAME_BYTES);
    assertEquals(0x9, pingDecoded.opcode);
    assertEquals("hb", new String(pingDecoded.payload, StandardCharsets.UTF_8));

    // 3. Proxy URL parsing & auto/custom/direct strategy
    VeilMcpRelayClient.ProxyTarget customAuth =
        VeilMcpRelayClient.parseCustomProxy("http://user%401:p%40ss@127.0.0.1:8888");
    assertNotNull(customAuth);
    assertEquals("127.0.0.1", customAuth.host);
    assertEquals(8888, customAuth.port);
    assertEquals("user@1", customAuth.username);
    assertEquals("p@ss", customAuth.password);

    VeilMcpRelayClient.ProxyTarget hostPortOnly = VeilMcpRelayClient.parseCustomProxy("127.0.0.1:7890");
    assertNotNull(hostPortOnly);
    assertEquals("127.0.0.1", hostPortOnly.host);
    assertEquals(7890, hostPortOnly.port);
    assertNull(VeilMcpRelayClient.parseCustomProxy("not-a-valid-proxy"));

    List<VeilMcpRelayClient.ProxyTarget> autoWithBuiltin =
        VeilMcpRelayClient.buildProxyCandidates("auto", "", 28101);
    assertEquals(3, autoWithBuiltin.size());
    assertEquals(28101, autoWithBuiltin.get(0).port);
    assertEquals(7890, autoWithBuiltin.get(1).port);
    assertTrue(autoWithBuiltin.get(2).isDirect());

    List<VeilMcpRelayClient.ProxyTarget> autoWith7890 =
        VeilMcpRelayClient.buildProxyCandidates("auto", "", 7890);
    assertEquals(2, autoWith7890.size());
    assertEquals(7890, autoWith7890.get(0).port);
    assertTrue(autoWith7890.get(1).isDirect());

    List<VeilMcpRelayClient.ProxyTarget> customOnly =
        VeilMcpRelayClient.buildProxyCandidates("custom", "http://127.0.0.1:8888", 28101);
    assertEquals(1, customOnly.size());
    assertEquals(8888, customOnly.get(0).port);

    List<VeilMcpRelayClient.ProxyTarget> directOnly =
        VeilMcpRelayClient.buildProxyCandidates("direct", "http://127.0.0.1:8888", 28101);
    assertEquals(1, directOnly.size());
    assertTrue(directOnly.get(0).isDirect());

    // 4. Loopback E2E test: fake Relay ServerSocket + fake local MCP ServerSocket
    final String expectedRelayToken = "unit-test-relay-token-01";
    final String mcpReqPayload = "{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"tools/list\"}";
    final String mcpRespPayload = "{\"jsonrpc\":\"2.0\",\"id\":42,\"result\":{\"tools\":[]}}";
    final java.util.concurrent.atomic.AtomicReference<String> seenRelayToken =
        new java.util.concurrent.atomic.AtomicReference<>("");
    final java.util.concurrent.atomic.AtomicReference<String> seenMcpSessionHeader =
        new java.util.concurrent.atomic.AtomicReference<>("");
    final java.util.concurrent.atomic.AtomicReference<String> seenMcpBody =
        new java.util.concurrent.atomic.AtomicReference<>("");
    final java.util.concurrent.atomic.AtomicReference<JSONObject> seenHttpRes =
        new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.concurrent.atomic.AtomicBoolean sawPong =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final CountDownLatch httpResLatch = new CountDownLatch(1);
    final CountDownLatch connectedLatch = new CountDownLatch(1);
    final CountDownLatch stoppedLatch = new CountDownLatch(1);

    try (
        ServerSocket fakeMcpServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        ServerSocket fakeRelayServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    ) {
      final int mcpPort = fakeMcpServer.getLocalPort();
      final int relayPort = fakeRelayServer.getLocalPort();

      Thread mcpThread = new Thread(() -> {
        try (Socket s = fakeMcpServer.accept()) {
          InputStream in = s.getInputStream();
          ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
          int state = 0;
          while (hdrBuf.size() < 16_384) {
            int b = in.read();
            if (b < 0) break;
            hdrBuf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
          }
          String hdrText = hdrBuf.toString(StandardCharsets.ISO_8859_1.name());
          int contentLen = 0;
          for (String line : hdrText.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
              String k = line.substring(0, colon).trim().toLowerCase();
              String v = line.substring(colon + 1).trim();
              if ("content-length".equals(k)) contentLen = Integer.parseInt(v);
              if ("mcp-session-id".equals(k)) seenMcpSessionHeader.set(v);
            }
          }
          byte[] body = new byte[contentLen];
          int off = 0;
          while (off < contentLen) {
            int n = in.read(body, off, contentLen - off);
            if (n < 0) break;
            off += n;
          }
          seenMcpBody.set(new String(body, StandardCharsets.UTF_8));
          byte[] respBytes = mcpRespPayload.getBytes(StandardCharsets.UTF_8);
          String httpResp =
              "HTTP/1.1 200 OK\r\n"
                  + "Content-Type: application/json; charset=utf-8\r\n"
                  + "Mcp-Session-Id: sess-beta21\r\n"
                  + "Content-Length: " + respBytes.length + "\r\n"
                  + "Connection: close\r\n\r\n";
          OutputStream os = s.getOutputStream();
          os.write(httpResp.getBytes(StandardCharsets.ISO_8859_1));
          os.write(respBytes);
          os.flush();
        } catch (Throwable ignored) {}
      });
      mcpThread.setDaemon(true);
      mcpThread.start();

      Thread relayThread = new Thread(() -> {
        try (Socket s = fakeRelayServer.accept()) {
          InputStream in = s.getInputStream();
          OutputStream out = s.getOutputStream();
          ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
          int state = 0;
          while (hdrBuf.size() < 16_384) {
            int b = in.read();
            if (b < 0) break;
            hdrBuf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
          }
          String hdrText = hdrBuf.toString(StandardCharsets.ISO_8859_1.name());
          String wsKey = "";
          for (String line : hdrText.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
              String k = line.substring(0, colon).trim().toLowerCase();
              String v = line.substring(colon + 1).trim();
              if ("sec-websocket-key".equals(k)) wsKey = v;
              if ("x-relay-token".equals(k)) seenRelayToken.set(v);
            }
          }
          String accept = VeilMcpRelayClient.computeWebSocketAccept(wsKey);
          String handshakeResp =
              "HTTP/1.1 101 Switching Protocols\r\n"
                  + "Upgrade: websocket\r\n"
                  + "Connection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
          out.write(handshakeResp.getBytes(StandardCharsets.ISO_8859_1));
          out.flush();

          // Read initial {"type":"ping"} from client
          VeilMcpRelayClient.WsFrame initPing = VeilMcpRelayClient.readFrame(in, 1024 * 1024);
          JSONObject initJson = new JSONObject(new String(initPing.payload, StandardCharsets.UTF_8));
          assertEquals("ping", initJson.getString("type"));

          // Send server-initiated unmasked WS PING(0x9) and verify PONG(0xA)
          byte[] pingPayload = "srv-hb".getBytes(StandardCharsets.UTF_8);
          byte[] srvPing = new byte[2 + pingPayload.length];
          srvPing[0] = (byte) 0x89;
          srvPing[1] = (byte) pingPayload.length;
          System.arraycopy(pingPayload, 0, srvPing, 2, pingPayload.length);
          out.write(srvPing);
          out.flush();

          VeilMcpRelayClient.WsFrame pongFrame = VeilMcpRelayClient.readFrame(in, 1024 * 1024);
          if (pongFrame.opcode == 0xA
              && "srv-hb".equals(new String(pongFrame.payload, StandardCharsets.UTF_8))) {
            sawPong.set(true);
          }

          // Send fragmented http_req across 2 WS frames (opcode 0x1 FIN=0, then 0x0 FIN=1)
          JSONObject reqHeaders = new JSONObject();
          reqHeaders.put("Content-Type", "application/json");
          reqHeaders.put("Mcp-Session-Id", "req-sess-1");
          JSONObject reqMsg = new JSONObject();
          reqMsg.put("type", "http_req");
          reqMsg.put("id", "req-beta21-1");
          reqMsg.put("method", "POST");
          reqMsg.put("path", "/mcp");
          reqMsg.put("headers", reqHeaders);
          reqMsg.put("bodyB64",
              Base64.getEncoder().encodeToString(mcpReqPayload.getBytes(StandardCharsets.UTF_8)));

          byte[] fullBytes = reqMsg.toString().getBytes(StandardCharsets.UTF_8);
          int split = fullBytes.length / 2;
          byte[] part1 = Arrays.copyOfRange(fullBytes, 0, split);
          byte[] part2 = Arrays.copyOfRange(fullBytes, split, fullBytes.length);

          // Unmasked server frames
          out.write(buildUnmaskedServerFrame(false, 0x1, part1));
          out.write(buildUnmaskedServerFrame(true, 0x0, part2));
          out.flush();

          // Wait for http_res frame
          while (true) {
            VeilMcpRelayClient.WsFrame f = VeilMcpRelayClient.readFrame(in, 4 * 1024 * 1024);
            if (f.opcode == 0x1) {
              JSONObject j = new JSONObject(new String(f.payload, StandardCharsets.UTF_8));
              if ("http_res".equals(j.optString("type"))) {
                seenHttpRes.set(j);
                httpResLatch.countDown();
                break;
              }
            }
          }
        } catch (Throwable ignored) {}
      });
      relayThread.setDaemon(true);
      relayThread.start();

      VeilMcpRelayClient client = new VeilMcpRelayClient();
      client.addStatusListener(snapshot -> {
        if (snapshot.status == VeilMcpRelayClient.Status.CONNECTED) {
          connectedLatch.countDown();
        } else if (snapshot.status == VeilMcpRelayClient.Status.STOPPED) {
          stoppedLatch.countDown();
        }
      });

      client.start(
          "ws://127.0.0.1:" + relayPort + "/_veil_mcp_agent",
          expectedRelayToken,
          VeilMcpRelayClient.PROXY_MODE_DIRECT,
          "",
          mcpPort
      );

      assertTrue("Relay client must reach CONNECTED", connectedLatch.await(5, TimeUnit.SECONDS));
      assertTrue("Relay client must reply http_res", httpResLatch.await(5, TimeUnit.SECONDS));
      assertEquals(expectedRelayToken, seenRelayToken.get());
      assertTrue("Relay client must answer WS PING with PONG", sawPong.get());
      assertEquals("req-sess-1", seenMcpSessionHeader.get());
      assertEquals(mcpReqPayload, seenMcpBody.get());

      JSONObject res = seenHttpRes.get();
      assertNotNull(res);
      assertEquals("req-beta21-1", res.getString("id"));
      assertEquals(200, res.getInt("status"));
      String decodedBody = new String(
          Base64.getDecoder().decode(res.getString("bodyB64")), StandardCharsets.UTF_8);
      assertEquals(mcpRespPayload, decodedBody);
      assertEquals("sess-beta21", res.getJSONObject("headers").optString("Mcp-Session-Id"));

      client.stop();
      assertTrue("Relay client must reach STOPPED", stoppedLatch.await(3, TimeUnit.SECONDS));
      assertFalse(client.isStarted());
      client.shutdown();
    }

    // 5. VeilKeepAliveService relay state & notification text contracts
    VeilKeepAliveService.resetStateForTests();
    try {
      assertFalse(VeilKeepAliveService.shouldServiceRun(false, false, false));
      assertTrue(VeilKeepAliveService.shouldServiceRun(false, false, true));
      assertTrue(VeilKeepAliveService.shouldServiceRun(false, true, true));

      assertEquals(
          "Veil MCP + 远程中继在线",
          VeilKeepAliveService.buildNotificationTitle(false, true, true, true));
      assertEquals(
          "MCP + 远程中继在线 · 端口 3090",
          VeilKeepAliveService.buildNotificationText(false, 0, true, 3090, "127.0.0.1", true, true));
      assertEquals(
          "MCP 在线 · 远程中继重连中",
          VeilKeepAliveService.buildNotificationText(false, 0, true, 3090, "127.0.0.1", true, false));
      assertEquals(
          "Veil 远程中继运行中",
          VeilKeepAliveService.buildNotificationTitle(false, false, true, false));

      VeilKeepAliveService.syncMcpRelayState(null, true, true);
      assertTrue(VeilKeepAliveService.isMcpRelayActive());
      assertTrue(VeilKeepAliveService.isMcpRelayConnected());
      VeilKeepAliveService.syncMcpRelayState(null, false, false);
      assertFalse(VeilKeepAliveService.isMcpRelayActive());
      assertFalse(VeilKeepAliveService.isMcpRelayConnected());
    } finally {
      VeilKeepAliveService.resetStateForTests();
    }

    // 6. Security contract: zero hardcoded real relay domains or tokens
    File relayClientFile = resolveGeckoAppFile("src/main/java/com/acid/browser/VeilMcpRelayClient.java");
    String relaySrc = new String(Files.readAllBytes(relayClientFile.toPath()), StandardCharsets.UTF_8);
    File mcpSheetFile = resolveGeckoAppFile("src/main/java/com/acid/browser/McpSheet.java");
    String mcpSheetSrc = new String(Files.readAllBytes(mcpSheetFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("No real relay domain in VeilMcpRelayClient", relaySrc.contains("ziro.eu.cc"));
    assertFalse("No real relay domain in McpSheet", mcpSheetSrc.contains("ziro.eu.cc"));
    assertTrue("McpSheet must use example placeholder", mcpSheetSrc.contains("wss://relay.example.com/_veil_mcp_agent"));
  }

  @Test
  public void beta22AiFileUploadStagingAndAttachmentContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20023);

    // 1. GeckoView FilePickerIntentSpec construction (single MIME, extensions, multiple, */* fallback, READ flag)
    BrowserController.FilePickerIntentSpec singleSpec =
        BrowserController.resolveGeckoFilePickerSpec(new String[] {"image/png"}, false);
    assertEquals("android.intent.action.GET_CONTENT", singleSpec.action);
    assertEquals("image/png", singleSpec.type);
    assertNull(singleSpec.extraMimeTypes);
    assertFalse(singleSpec.allowMultiple);
    assertTrue(singleSpec.grantReadUriPermission);

    BrowserController.FilePickerIntentSpec extMultiSpec =
        BrowserController.resolveGeckoFilePickerSpec(
            new String[] {".pdf", ".jpg", "image/webp"}, true);
    assertEquals("*/*", extMultiSpec.type);
    assertNotNull(extMultiSpec.extraMimeTypes);
    assertEquals(3, extMultiSpec.extraMimeTypes.length);
    assertEquals("application/pdf", extMultiSpec.extraMimeTypes[0]);
    assertEquals("image/jpeg", extMultiSpec.extraMimeTypes[1]);
    assertEquals("image/webp", extMultiSpec.extraMimeTypes[2]);
    assertTrue(extMultiSpec.allowMultiple);
    assertTrue(extMultiSpec.grantReadUriPermission);

    BrowserController.FilePickerIntentSpec wildcardSpec =
        BrowserController.resolveGeckoFilePickerSpec(new String[] {"*/*"}, true);
    assertEquals("*/*", wildcardSpec.type);
    assertNull(wildcardSpec.extraMimeTypes);
    assertTrue(wildcardSpec.allowMultiple);
    assertTrue(wildcardSpec.grantReadUriPermission);

    // 2. VeilGeckoFileStager filename sanitization, traversal guard, and MIME extension completion
    assertEquals("passwd", VeilGeckoFileStager.sanitizeFileName("../../etc/passwd"));
    assertEquals("photo.jpg", VeilGeckoFileStager.sanitizeFileName("DCIM\\Camera\\photo.jpg"));
    assertEquals("upload", VeilGeckoFileStager.sanitizeFileName(".."));
    assertEquals("upload", VeilGeckoFileStager.sanitizeFileName("."));
    assertEquals("upload", VeilGeckoFileStager.sanitizeFileName("   "));
    assertEquals("upload", VeilGeckoFileStager.sanitizeFileName(null));

    StringBuilder longStem = new StringBuilder();
    for (int i = 0; i < 150; i++) longStem.append('a');
    String longSanitized = VeilGeckoFileStager.sanitizeFileName(longStem + ".png");
    assertTrue(longSanitized.length() <= 120);
    assertTrue(longSanitized.endsWith(".png"));

    assertEquals("1000012345.jpg",
        VeilGeckoFileStager.ensureExtensionForMime("1000012345", "image/jpeg"));
    assertEquals("1000012345.png",
        VeilGeckoFileStager.ensureExtensionForMime("1000012345", "image/png"));
    assertEquals("1000012345.webp",
        VeilGeckoFileStager.ensureExtensionForMime("1000012345", "image/webp"));
    assertEquals("document.pdf",
        VeilGeckoFileStager.ensureExtensionForMime("document", "application/pdf"));
    assertEquals("already.png",
        VeilGeckoFileStager.ensureExtensionForMime("already.png", "image/jpeg"));

    // 3. Streaming stage copy, content fidelity, deduplication, size limit, and 2h expiry cleanup
    File tempCacheRoot = Files.createTempDirectory("veil_gecko_stage_test").toFile();
    try {
      File uploadsRoot = new File(tempCacheRoot, VeilGeckoFileStager.UPLOAD_CACHE_SUBDIR);
      File expiredDir = new File(uploadsRoot, "1000_1");
      assertTrue(expiredDir.mkdirs());
      File expiredFile = new File(expiredDir, "old.jpg");
      Files.write(expiredFile.toPath(), new byte[] {1, 2, 3});
      long nowMs = System.currentTimeMillis();
      assertTrue(expiredFile.setLastModified(nowMs - VeilGeckoFileStager.STALE_STAGE_MAX_AGE_MS - 60_000L));
      assertTrue(expiredDir.setLastModified(nowMs - VeilGeckoFileStager.STALE_STAGE_MAX_AGE_MS - 60_000L));

      File freshDir = new File(uploadsRoot, "2000_2");
      assertTrue(freshDir.mkdirs());
      File freshFile = new File(freshDir, "recent.png");
      Files.write(freshFile.toPath(), new byte[] {4, 5, 6});
      assertTrue(freshFile.setLastModified(nowMs - 5_000L));
      assertTrue(freshDir.setLastModified(nowMs - 5_000L));

      int cleaned = VeilGeckoFileStager.cleanupExpiredUploads(
          tempCacheRoot, nowMs, VeilGeckoFileStager.STALE_STAGE_MAX_AGE_MS);
      assertEquals(1, cleaned);
      assertFalse("Expired upload dir (>2h) must be cleaned", expiredDir.exists());
      assertTrue("Fresh upload dir (<2h) must be preserved", freshDir.exists());

      byte[] sampleBytes = "fake-jpeg-payload-for-ai-upload".getBytes(StandardCharsets.UTF_8);
      File batchDir = new File(uploadsRoot, "batch_live");
      File staged1 = VeilGeckoFileStager.stageStreamToDir(
          batchDir,
          new ByteArrayInputStream(sampleBytes),
          "1000012345",
          "image/jpeg",
          VeilGeckoFileStager.MAX_STAGE_FILE_BYTES);
      assertEquals("1000012345.jpg", staged1.getName());
      assertTrue(Arrays.equals(sampleBytes, Files.readAllBytes(staged1.toPath())));

      File staged2 = VeilGeckoFileStager.stageStreamToDir(
          batchDir,
          new ByteArrayInputStream(sampleBytes),
          "1000012345",
          "image/jpeg",
          VeilGeckoFileStager.MAX_STAGE_FILE_BYTES);
      assertEquals("1000012345_1.jpg", staged2.getName());

      boolean threwSizeCap = false;
      try {
        VeilGeckoFileStager.stageStreamToDir(
            batchDir,
            new ByteArrayInputStream(new byte[64]),
            "too_big.pdf",
            "application/pdf",
            16L);
      } catch (java.io.IOException expected) {
        threwSizeCap = true;
      }
      assertTrue("Oversized staged file must fail safely", threwSizeCap);
      assertFalse("Failed oversized file must not linger on disk",
          new File(batchDir, "too_big.pdf").exists());
    } finally {
      deleteDirRecursive(tempCacheRoot);
    }

    // 4. PromptLatch single-shot + error fallback + AgentAttachmentHelper limits/sanitization
    VeilGeckoPromptHelper.PromptLatch<String> latch = new VeilGeckoPromptHelper.PromptLatch<>();
    final AtomicInteger confirmHits = new AtomicInteger(0);
    final AtomicInteger dismissHits = new AtomicInteger(0);
    assertEquals("ok", latch.completeOnce(
        () -> {
          confirmHits.incrementAndGet();
          return "ok";
        },
        () -> {
          dismissHits.incrementAndGet();
          return "dismiss";
        }));
    assertNull(latch.dismissIfPending(
        () -> {
          dismissHits.incrementAndGet();
          return "dismiss";
        }));
    assertEquals(1, confirmHits.get());
    assertEquals(0, dismissHits.get());

    List<String> sixItems = Arrays.asList("a", "b", "c", "d", "e", "f");
    AgentAttachmentHelper.LimitedSelection<String> clampedFromZero =
        AgentAttachmentHelper.clampToMaxAttachments(sixItems, 0);
    assertEquals(AgentAttachmentHelper.MAX_ATTACHMENTS, clampedFromZero.accepted.size());
    assertEquals(1, clampedFromZero.trimmedCount);

    AgentAttachmentHelper.LimitedSelection<String> clampedWithThreePending =
        AgentAttachmentHelper.clampToMaxAttachments(sixItems, 3);
    assertEquals(2, clampedWithThreePending.accepted.size());
    assertEquals(4, clampedWithThreePending.trimmedCount);

    assertEquals("photo.jpg", AgentAttachmentHelper.ensureExtensionFromMime("photo", "image/jpeg"));
    assertEquals("doc.pdf", AgentAttachmentHelper.ensureExtensionFromMime("doc", "application/pdf"));

    // 5. Source wiring contracts across GeckoView + Built-in Acid Agent
    File promptHelperFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoPromptHelper.java");
    String promptHelperSrc = new String(Files.readAllBytes(promptHelperFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(promptHelperSrc.contains("VeilGeckoFileStager.stageUrisAsync("));
    assertTrue(promptHelperSrc.contains("Log.w(TAG,"));
    assertTrue(promptHelperSrc.contains("session.setActive(true)"));

    File ctrlFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserController.java");
    String ctrlSrc = new String(Files.readAllBytes(ctrlFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(ctrlSrc.contains("buildGeckoFilePickerIntent(mimeTypes, allowMultiple)"));
    assertTrue(ctrlSrc.contains("Intent.FLAG_GRANT_READ_URI_PERMISSION"));
    assertTrue(ctrlSrc.contains("reactivateGeckoTabForFileResult(targetTabId)"));

    File actFile = resolveGeckoAppFile("src/main/java/com/acid/browser/BrowserActivity.java");
    String actSrc = new String(Files.readAllBytes(actFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(actSrc.contains("new Intent(Intent.ACTION_OPEN_DOCUMENT)"));

    File attachHelperFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AgentAttachmentHelper.java");
    String attachSrc = new String(Files.readAllBytes(attachHelperFile.toPath()), StandardCharsets.UTF_8);
    int pickerIdx = attachSrc.indexOf("buildAttachmentPickerIntent(");
    int pickerEnd = attachSrc.indexOf("clampToMaxAttachments(", pickerIdx);
    String pickerBody = attachSrc.substring(pickerIdx, pickerEnd);
    assertTrue(pickerBody.contains("Intent.FLAG_GRANT_READ_URI_PERMISSION"));
    assertFalse("READ_URI_PERMISSION must not be skipped for ACTION_GET_CONTENT fallback",
        pickerBody.contains("if (useOpenDocument)"));

    File floatingFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AgentFloatingView.java");
    String floatingSrc = new String(Files.readAllBytes(floatingFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(floatingSrc.contains("mPendingAttachmentsScroll.requestLayout()"));
    assertTrue(floatingSrc.contains("未能读取所选文件，请重试"));
  }

  @Test
  public void pureFirefoxFingerprintEnvAndLegacyMigration() throws Exception {
    assertEquals("161", VeilContainerEnv.resolveFirefoxMajorFromUa(
        "Mozilla/5.0 (Android 10; Mobile; rv:161.0) Gecko/161.0 Firefox/161.0"));
    assertEquals("161", VeilContainerEnv.resolveFirefoxMajorFromUa(null));
    assertEquals("161", VeilContainerEnv.resolveFirefoxMajorFromUa("Mozilla/5.0 Chrome/130.0"));

    // Even seed (424242L) resolves desktop to WIN_FIREFOX; odd seed (424243L) resolves to MAC_FIREFOX
    VeilContainerEnv.Profile usProfile = VeilContainerEnv.createPreset(VeilContainerEnv.PRESET_US_EN, 424242L);
    String mobileUa = VeilContainerEnv.buildEffectiveUa(null, usProfile, false);
    assertTrue(mobileUa.contains("Android 10; Mobile; rv:161.0"));
    assertTrue(mobileUa.contains("Gecko/161.0 Firefox/161.0"));
    assertFalse(mobileUa.contains("Chrome/"));
    assertFalse(mobileUa.contains("AppleWebKit/"));
    assertFalse(mobileUa.contains("Pixel 8"));

    String desktopWinUa = VeilContainerEnv.buildEffectiveUa(null, usProfile, true);
    assertTrue(desktopWinUa.contains("Windows NT 10.0; Win64; x64; rv:161.0"));
    assertTrue(desktopWinUa.contains("Firefox/161.0"));
    assertFalse(desktopWinUa.contains("Chrome/"));
    VeilContainerEnv.DeviceSpec resolvedWin = VeilContainerEnv.resolveEffectiveDevice(usProfile, true);
    assertNotNull(resolvedWin);
    assertEquals("win-firefox", resolvedWin.id);

    VeilContainerEnv.Profile oddSeedProfile = VeilContainerEnv.createPreset(VeilContainerEnv.PRESET_US_EN, 424243L);
    VeilContainerEnv.DeviceSpec resolvedOddMac = VeilContainerEnv.resolveEffectiveDevice(oddSeedProfile, true);
    assertNotNull(resolvedOddMac);
    assertEquals("mac-firefox", resolvedOddMac.id);

    VeilContainerEnv.Profile macProfile = new VeilContainerEnv.Profile(
        "c_mac",
        VeilContainerEnv.PRESET_US_EN,
        "America/New_York",
        "en-US",
        Arrays.asList("en-US", "en"),
        "en-US,en;q=0.9",
        "mac-chrome",
        123L,
        VeilContainerEnv.WEBRTC_SANITIZE,
        true,
        ""
    );
    VeilContainerEnv.DeviceSpec resolvedMac = VeilContainerEnv.resolveEffectiveDevice(macProfile, true);
    assertNotNull(resolvedMac);
    assertEquals("mac-firefox", resolvedMac.id);
    assertEquals("Apple", resolvedMac.glVendor);
    assertEquals("Apple M2", resolvedMac.glRenderer);

    VeilContainerEnv.DeviceSpec legacyWin = VeilContainerEnv.findDevice("win-chrome");
    assertNotNull(legacyWin);
    assertEquals("win-firefox", legacyWin.id);

    for (VeilContainerEnv.DeviceSpec dev : VeilContainerEnv.MOBILE_DEVICES) {
      assertFalse("Mobile GL vendor must not contain Google Inc.: " + dev.glVendor,
          dev.glVendor.contains("Google Inc."));
      assertFalse("Mobile GL renderer must not contain ANGLE: " + dev.glRenderer,
          dev.glRenderer.contains("ANGLE"));
      assertEquals("Linux aarch64", dev.platform);
    }

    assertNull(VeilContainerEnv.buildGeckoSessionUaOverride(null, VeilContainerEnv.NATIVE, false));
    assertNotNull(VeilContainerEnv.buildGeckoSessionUaOverride(null, VeilContainerEnv.NATIVE, true));
    assertEquals(mobileUa, VeilContainerEnv.buildGeckoSessionUaOverride(null, usProfile, false));

    VeilContainerEnv.Profile proxyProfile = new VeilContainerEnv.Profile(
        "c_us",
        VeilContainerEnv.PRESET_US_EN,
        "America/New_York",
        "en-US",
        Arrays.asList("en-US", "en"),
        "en-US,en;q=0.9",
        "pixel-8",
        424242L,
        VeilContainerEnv.WEBRTC_SANITIZE,
        false,
        "socks5://127.0.0.1:1080"
    );
    JSONObject envSanitize = VeilContainerEnv.toGeckoEnvJson(null, proxyProfile, true);
    assertTrue(envSanitize.getBoolean("isolated"));
    assertTrue(envSanitize.getBoolean("gpc"));
    assertFalse(envSanitize.getBoolean("desktop"));
    assertEquals("sanitize", envSanitize.getString("webrtc"));
    assertEquals("sanitize", envSanitize.getString("webrtcMode"));
    assertEquals("America/New_York", envSanitize.getString("timezone"));
    assertEquals("en-US", envSanitize.getString("language"));
    assertEquals(424242L, envSanitize.getLong("seed"));
    assertTrue(envSanitize.getLong("canvasSeed") != 0L);
    assertTrue(envSanitize.getLong("audioSeed") != 0L);
    assertTrue(envSanitize.has("mobileSpec"));
    assertTrue(envSanitize.has("desktopSpec"));
    assertEquals("Linux aarch64", envSanitize.getJSONObject("mobileSpec").getString("platform"));
    assertEquals("Win32", envSanitize.getJSONObject("desktopSpec").getString("platform"));

    VeilContainerEnv.Profile blockRtcProfile = new VeilContainerEnv.Profile(
        "c_blk",
        VeilContainerEnv.PRESET_US_EN,
        "America/New_York",
        "en-US",
        Arrays.asList("en-US", "en"),
        "en-US,en;q=0.9",
        "pixel-8",
        424242L,
        VeilContainerEnv.WEBRTC_BLOCK,
        true,
        ""
    );
    JSONObject envBlock = VeilContainerEnv.toGeckoEnvJson(null, blockRtcProfile, false);
    assertFalse(envBlock.getBoolean("gpc"));
    assertTrue(envBlock.getBoolean("desktop"));
    assertEquals("block", envBlock.getString("webrtc"));
    assertEquals("block", envBlock.getString("webrtcMode"));

    // PRESET_AUTO preserves empty timezone & languages (never forces America/New_York or en-US)
    VeilContainerEnv.Profile autoProfile = VeilContainerEnv.createPreset(VeilContainerEnv.PRESET_AUTO, 1337L);
    JSONObject envAuto = VeilContainerEnv.toGeckoEnvJson(null, autoProfile, true);
    assertTrue(envAuto.getBoolean("isolated"));
    assertEquals("", envAuto.getString("timezone"));
    assertFalse(envAuto.has("timezoneOffsetMin"));
    assertEquals("", envAuto.getString("language"));
    assertEquals(0, envAuto.getJSONArray("languages").length());
    assertEquals("", envAuto.getString("acceptLanguage"));
    assertTrue(envAuto.getLong("canvasSeed") != 0L);
    assertTrue(envAuto.getLong("audioSeed") != 0L);

    // Asia/Shanghai emits exact timezoneOffsetMin (-480); America/New_York emits 240 or 300
    VeilContainerEnv.Profile cnProfile = VeilContainerEnv.createPreset(VeilContainerEnv.PRESET_CN_ZH, 777L);
    JSONObject envCn = VeilContainerEnv.toGeckoEnvJson(null, cnProfile, true);
    assertEquals("Asia/Shanghai", envCn.getString("timezone"));
    assertEquals(-480, envCn.getInt("timezoneOffsetMin"));
    int nyOff = envSanitize.getInt("timezoneOffsetMin");
    assertTrue("Expected America/New_York offset 240 or 300, got " + nyOff, nyOff == 240 || nyOff == 300);

    assertEquals(20029, BuildInfo.VERSION_CODE);
    assertEquals("0.2.0-beta.28", BuildInfo.VERSION_NAME);

    File manifestFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/manifest.json");
    String manifestSrc = new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8);
    JSONObject manifestJson = new JSONObject(manifestSrc);
    assertTrue(manifestJson.getJSONArray("web_accessible_resources").toString().contains("cfg.json"));
    JSONArray cs = manifestJson.getJSONArray("content_scripts");
    JSONObject firstCs = cs.getJSONObject(0);
    assertEquals("fp_stealth.js", firstCs.getJSONArray("js").getString(0));
    assertEquals("document_start", firstCs.getString("run_at"));
    assertTrue(firstCs.getBoolean("all_frames"));
    assertTrue(firstCs.getBoolean("match_about_blank"));

    File cfgFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/cfg.json");
    assertTrue(cfgFile.isFile());
    assertEquals("{}", new String(Files.readAllBytes(cfgFile.toPath()), StandardCharsets.UTF_8).trim());
  }

  @Test
  public void beta24XrayWrapperFixesAndContainerProfileActionsContract() throws Exception {
    assertEquals(20029, BuildInfo.VERSION_CODE);
    assertEquals("0.2.0-beta.28", BuildInfo.VERSION_NAME);

    // 1. fp_stealth.js XrayWrapper, safeApply, content.XMLHttpRequest & compartment isolation source contracts
    File stealthFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/fp_stealth.js");
    String stealthSrc = new String(Files.readAllBytes(stealthFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("Must not compare Xray getter identity against page getter identity",
        stealthSrc.contains("xDesc.get !== pDesc.get"));
    assertFalse("Must not compare Xray vs page descriptors via sandbox Object.getOwnPropertyDescriptor",
        stealthSrc.contains("xDesc && pDesc && xDesc.get && pDesc.get"));
    assertTrue("Must track cross-sandbox state on Xray expando __veilFpStealthDone",
        stealthSrc.contains("xray.__veilFpStealthDone === true")
            && stealthSrc.contains("xray.__veilFpStealthDone = true"));
    assertTrue("defineProp must use page-realm W.Object.defineProperty",
        stealthSrc.contains("var Obj = (W && W.Object) || Object;"));
    assertTrue("defineProp must bridge page-domain Proxy values via new Obj()",
        stealthSrc.contains("desc && desc.isPageValue") && stealthSrc.contains("var pageDesc = new Obj();"));
    assertTrue("Must use sandbox Function.prototype.apply via safeApply to avoid Xray length errors",
        stealthSrc.contains("var _sandboxApply = Function.prototype.apply;")
            && stealthSrc.contains("function safeApply("));
    assertFalse("Must not invoke raw .apply( on page functions from sandbox wrappers",
        stealthSrc.contains(".apply("));
    assertTrue("loadEnvSync must prefer content.XMLHttpRequest for container context",
        stealthSrc.contains("content.XMLHttpRequest"));

    File bgFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/background.js");
    String bgSrc = new String(Files.readAllBytes(bgFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("handleBeforeRequest must fall back to browser.tabs.get when tabIdToContext is missing",
        bgSrc.contains("browser.tabs.get(tabId)"));

    // 2. AcidSandboxTools container_profile & set_container_profile source contracts
    File toolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String toolsSrc = new String(Files.readAllBytes(toolsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(toolsSrc.contains("\"container_profile\".equals(action)"));
    assertTrue(toolsSrc.contains("\"set_container_profile\".equals(action)"));
    assertTrue(toolsSrc.contains("\"container_profile\", \"set_container_profile\""));
    assertTrue(toolsSrc.contains("mController.updateContainerAndSync("));
    assertTrue(toolsSrc.contains("mController.syncGeckoProxyRoutesAsync("));
    assertTrue(toolsSrc.contains("mController.reloadTab("));

    // 3. Pure Java behavioral verification for resolveContainerForProfileAction / applyProfileOverrides / buildContainerProfileJson
    File tmpDir = Files.createTempDirectory("veil_beta24_profile_test").toFile();
    File containersFile = new File(tmpDir, "veil_containers.json");
    File legacyFile = new File(tmpDir, "veil_container_env.json");
    VeilContainerManager cm = new VeilContainerManager(containersFile, legacyFile);
    try {
      VeilContainerManager.Container c = cm.createContainerWithProfileAndColor(
          "SurveyUS",
          "#3B82F6",
          VeilContainerEnv.createPreset(VeilContainerEnv.PRESET_AUTO, 12345L),
          "http://127.0.0.1:7890",
          true
      );
      assertNotNull(c);

      AcidSandboxTools.ResolvedContainerTarget byLabel =
          AcidSandboxTools.resolveContainerForProfileAction(cm, new JSONObject().put("name", "SurveyUS"), "default");
      assertNull(byLabel.error);
      assertEquals(c.id, byLabel.container.id);

      AcidSandboxTools.ResolvedContainerTarget byFallback =
          AcidSandboxTools.resolveContainerForProfileAction(cm, new JSONObject(), c.id);
      assertNull(byFallback.error);
      assertEquals(c.id, byFallback.container.id);

      JSONObject patchArgs = new JSONObject()
          .put("preset", "us-en")
          .put("timezone", "America/Chicago")
          .put("locale", "en-US")
          .put("webrtc", "block")
          .put("device", "sm-s921b")
          .put("desktop", true)
          .put("randomize", true);
      AcidSandboxTools.ProfileOverrideResult overridden = AcidSandboxTools.applyProfileOverrides(
          c.profile, patchArgs, c.id, c.proxyUrl);
      assertNull(overridden.error);
      assertNotNull(overridden.profile);
      assertEquals("http://127.0.0.1:7890", overridden.profile.proxyUrl);
      assertEquals("us-en", overridden.profile.preset);
      assertEquals("America/Chicago", overridden.profile.timezone);
      assertEquals("en-US", overridden.profile.locale);
      assertEquals("block", overridden.profile.webrtcMode);
      assertEquals("sm-s921b", overridden.profile.device);
      assertTrue(overridden.profile.desktop);
      assertTrue(overridden.profile.seed != 0L);

      cm.updateContainer(c.id, c.label, overridden.profile, c.proxyUrl, c.keep);
      JSONObject profJson = AcidSandboxTools.buildContainerProfileJson(cm.getContainer(c.id));
      assertTrue(profJson.getBoolean("success"));
      assertEquals(c.id, profJson.getString("id"));
      assertEquals("SurveyUS", profJson.getString("label"));
      assertTrue(profJson.getBoolean("keep"));
      JSONObject prof = profJson.getJSONObject("profile");
      assertEquals("us-en", prof.getString("preset"));
      assertTrue(prof.getBoolean("isolated"));
      assertEquals("America/Chicago", prof.getString("timezone"));
      assertEquals("en-US", prof.getString("locale"));
      assertEquals("block", prof.getString("webrtc"));
      assertEquals("sm-s921b", prof.getString("device"));
      assertTrue(prof.getBoolean("desktop"));

      // Validation errors
      assertNotNull(AcidSandboxTools.applyProfileOverrides(
          c.profile, new JSONObject().put("timezone", "Mars/Olympus"), c.id, c.proxyUrl).error);
      assertNotNull(AcidSandboxTools.applyProfileOverrides(
          c.profile, new JSONObject().put("webrtc", "invalid"), c.id, c.proxyUrl).error);
      assertNotNull(AcidSandboxTools.applyProfileOverrides(
          c.profile, new JSONObject().put("device", "no-such-device"), c.id, c.proxyUrl).error);
      assertNotNull(AcidSandboxTools.applyProfileOverrides(
          c.profile, new JSONObject().put("preset", "no-such-preset"), c.id, c.proxyUrl).error);
    } finally {
      cm.shutdown();
      deleteDirRecursive(tmpDir);
    }

    // 4. beta.26 ETP / CookieBehavior & per-tab set_mode contracts
    File rtFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoRuntime.java");
    String rtSrc = new String(Files.readAllBytes(rtFile.toPath()), StandardCharsets.UTF_8);
    assertFalse("Must not enable Gecko ETP FINGERPRINTING that clashes with fp_stealth.js",
        rtSrc.contains("AntiTracking.FINGERPRINTING"));
    assertFalse("Must not enable Gecko EtpLevel.STRICT",
        rtSrc.contains("EtpLevel.STRICT"));
    assertTrue("Must accept third-party cookies within isolated container stores",
        rtSrc.contains("CookieBehavior.ACCEPT_ALL"));
    assertTrue("set_mode must route explicit tab_id via setDesktopModeForTab",
        toolsSrc.contains("mController.setDesktopModeForTab("));
  }

  @Test
  public void beta27DialogsHumanDragAndXrayDocElementContracts() throws Exception {
    assertEquals(20029, BuildInfo.VERSION_CODE);
    assertEquals("0.2.0-beta.28", BuildInfo.VERSION_NAME);

    // 1. VeilGeckoPromptHelper dialog event buffer, consume semantics & AutoPromptPolicy contracts
    VeilGeckoPromptHelper helper = new VeilGeckoPromptHelper(null, null);
    assertFalse(helper.shouldAutoHandle(null, "alert"));
    helper.setAutoPromptPolicy((session, type) -> true);
    helper.setAutoPromptPredicate((session, type) -> true);
    helper.recordDialog(null, "alert", "AlertTitle", "Session expired", "dismissed", true, 1000L);
    helper.recordDialog(null, "confirm", "ConfirmTitle", "Submit form?", "confirmed", true, 2000L);

    VeilGeckoPromptHelper.DialogEvent last = helper.getLastDialog(null);
    assertNotNull(last);
    assertEquals("confirm", last.type);
    assertEquals("Submit form?", last.message);
    assertEquals("confirmed", last.action);
    assertTrue(last.autoHandled);

    List<VeilGeckoPromptHelper.DialogEvent> peeked = helper.getRecentDialogs(null, 10);
    assertEquals(2, peeked.size());
    assertEquals("alert", peeked.get(0).type);
    assertEquals("confirm", peeked.get(1).type);

    List<VeilGeckoPromptHelper.DialogEvent> consumedOne = helper.consumeRecentDialogs(null, 1);
    assertEquals(1, consumedOne.size());
    assertEquals("confirm", consumedOne.get(0).type);
    assertEquals("alert", helper.getLastDialog(null).type);

    List<VeilGeckoPromptHelper.DialogEvent> consumedRest = helper.consumeRecentDialogs(null, 10);
    assertEquals(1, consumedRest.size());
    assertNull(helper.getLastDialog(null));

    for (int i = 0; i < 25; i++) {
      helper.recordDialog(null, "alert", "", "msg-" + i, "dismissed", true, 3000L + i);
    }
    List<VeilGeckoPromptHelper.DialogEvent> capped = helper.getRecentDialogs(null, 50);
    assertEquals(20, capped.size());
    assertEquals("msg-5", capped.get(0).message);
    assertEquals("msg-24", capped.get(19).message);

    // 2. BrowserController 30s automated-window & background auto-handle policy
    long now = 1_000_000L;
    assertTrue("Background tab must auto-handle prompts",
        BrowserController.shouldAutoHandlePromptForTab(false, 0L, now));
    assertFalse("Foreground manual tab (never automated) must still show AlertDialog",
        BrowserController.shouldAutoHandlePromptForTab(true, 0L, now));
    assertTrue("Foreground tab automated within 30s must auto-handle prompts",
        BrowserController.shouldAutoHandlePromptForTab(true, now - 5_000L, now));
    assertFalse("Foreground tab automated >30s ago must revert to manual AlertDialog",
        BrowserController.shouldAutoHandlePromptForTab(true, now - 45_000L, now));

    // 3. AcidSandboxTools schema, markTabAutomated, last_dialog & dialogs action contracts
    assertTrue(AcidSandboxTools.shouldMarkTabAutomated("eval"));
    assertTrue(AcidSandboxTools.shouldMarkTabAutomated("click"));
    assertTrue(AcidSandboxTools.shouldMarkTabAutomated("drag"));
    assertTrue(AcidSandboxTools.shouldMarkTabAutomated("observe"));
    assertTrue(AcidSandboxTools.shouldMarkTabAutomated("read"));
    assertFalse(AcidSandboxTools.shouldMarkTabAutomated("containers"));

    VeilGeckoPromptHelper.DialogEvent recentAuto =
        new VeilGeckoPromptHelper.DialogEvent("alert", "Notice", "Done!", "dismissed", true, now - 1200L);
    JSONObject lastDlgJson = AcidSandboxTools.buildLastDialogJson(recentAuto, now, 60_000L);
    assertNotNull(lastDlgJson);
    assertEquals("alert", lastDlgJson.getString("type"));
    assertEquals("Done!", lastDlgJson.getString("message"));
    assertEquals(1200L, lastDlgJson.getLong("age_ms"));
    assertNull("Stale >60s dialog must not be attached",
        AcidSandboxTools.buildLastDialogJson(recentAuto, now + 70_000L, 60_000L));
    assertNull("Manual non-auto-handled dialog must not be attached as auto last_dialog",
        AcidSandboxTools.buildLastDialogJson(
            new VeilGeckoPromptHelper.DialogEvent("alert", "", "Manual", "dismissed", false, now),
            now, 60_000L));

    JSONArray mcpTools = AcidSandboxTools.buildMcpToolsList();
    JSONObject mcpBrowser = null;
    for (int i = 0; i < mcpTools.length(); i++) {
      JSONObject t = mcpTools.getJSONObject(i);
      if ("browser".equals(t.optString("name"))) mcpBrowser = t;
    }
    assertNotNull(mcpBrowser);
    JSONObject props = mcpBrowser.getJSONObject("inputSchema").getJSONObject("properties");
    assertTrue(props.has("trusted"));
    assertTrue(props.getJSONObject("action").getJSONArray("enum").toString().contains("\"dialogs\""));
    assertTrue(props.getJSONObject("coord_space").getJSONArray("enum").toString().contains("\"css\""));

    File promptFile = resolveGeckoAppFile("src/main/java/com/ziro/veil/gecko/VeilGeckoPromptHelper.java");
    String promptSrc = new String(Files.readAllBytes(promptFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(promptSrc.contains("shouldAutoHandle(session, \"alert\")"));
    assertTrue(promptSrc.contains("shouldAutoHandle(session, \"confirm\")"));
    assertTrue(promptSrc.contains("prompt.confirm(ButtonPrompt.Type.POSITIVE)"));
    assertTrue(promptSrc.contains("shouldAutoHandle(session, \"prompt\")"));

    File toolsFile = resolveGeckoAppFile("src/main/java/com/acid/browser/AcidSandboxTools.java");
    String toolsSrc = new String(Files.readAllBytes(toolsFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(toolsSrc.contains("\"dialogs\".equals(action)"));
    assertTrue(toolsSrc.contains("mController.markTabAutomated(trackedTabId)"));
    assertTrue(toolsSrc.contains("dragWithOptionsSync("));

    // 4. WebAutomationDriver human drag trajectory, finger MotionEvent & trusted flash-switch contracts
    WebAutomationDriver.HumanDragTrajectory traj = WebAutomationDriver.buildHumanDragTrajectory(
        100f, 300f, 340f, 300f, 750L, new java.util.Random(42L));
    assertTrue("Expected 22..36 steps, got " + traj.steps.size(),
        traj.steps.size() >= 22 && traj.steps.size() <= 36);
    assertTrue("Expected startPauseMs in 45..85, got " + traj.startPauseMs,
        traj.startPauseMs >= 45L && traj.startPauseMs <= 85L);
    assertTrue("Expected endPauseMs in 60..120, got " + traj.endPauseMs,
        traj.endPauseMs >= 60L && traj.endPauseMs <= 120L);
    WebAutomationDriver.DragStep firstStep = traj.steps.get(0);
    WebAutomationDriver.DragStep midStep = traj.steps.get(traj.steps.size() / 2);
    WebAutomationDriver.DragStep prevMid = traj.steps.get(traj.steps.size() / 2 - 1);
    WebAutomationDriver.DragStep finalStep = traj.steps.get(traj.steps.size() - 1);
    assertTrue("Middle step must move faster than ease-in start step",
        (midStep.x - prevMid.x) > (firstStep.x - 100f));
    assertEquals(340f, finalStep.x, 0.001f);
    assertEquals(300f, finalStep.y, 0.001f);
    boolean hasYVariation = false;
    for (int i = 0; i < traj.steps.size() - 1; i++) {
      if (Math.abs(traj.steps.get(i).y - 300f) > 0.05f) {
        hasYVariation = true;
        break;
      }
    }
    assertTrue("Human drag trajectory must include subtle non-linear Y arc/jitter", hasYVariation);

    BrowserController.TabSession bgTab = new BrowserController.TabSession(22, null, "c1");
    bgTab.usingGecko = true;
    bgTab.url = "https://captcha.example.com";
    BrowserController.TabSession fgTab = new BrowserController.TabSession(1, null, "default");
    fgTab.usingGecko = true;
    final AtomicInteger switchCalls = new AtomicInteger(0);
    WebAutomationDriver flashFailDriver = new WebAutomationDriver(null, new WebAutomationDriver.AutomationHost() {
      @Override public BrowserController.TabSession getActiveTab() { return fgTab; }
      @Override public BrowserController.TabSession getTargetTab() { return bgTab; }
      @Override public boolean isTargetTabActive() { return false; }
      @Override public AgentOverlayView getOverlayView() { return null; }
      @Override public UserscriptManager getUserscriptManager() { return null; }
      @Override public void loadUrl(String url) {}
      @Override public void emitLog(String log) {}
      @Override public boolean isSomEnabled() { return false; }
      @Override public boolean isDesktopMode() { return false; }
      @Override public int getBlockedDeepLinksCount() { return 0; }
      @Override public String getLastBlockedDeepLink() { return ""; }
      @Override public int getTriggeredDownloadsCount() { return 0; }
      @Override public String getLastTriggeredDownloadInfo() { return ""; }
      @Override public boolean switchToTabForAutomation(int tabId) {
        switchCalls.incrementAndGet();
        return false;
      }
    });
    JSONObject nanErr = flashFailDriver.dragWithOptionsSync(Double.NaN, 10, 100, 10, "css", 750L, false);
    assertFalse(nanErr.optBoolean("ok", true));
    assertEquals("INVALID_COORDINATE", nanErr.optString("error"));
    JSONObject flashErr = flashFailDriver.dragWithOptionsSync(50, 200, 250, 200, "view", 750L, true);
    assertFalse(flashErr.optBoolean("ok", true));
    assertEquals("FLASH_SWITCH_FAILED", flashErr.optString("error"));
    assertEquals(1, switchCalls.get());

    File driverFile = resolveGeckoAppFile("src/main/java/com/acid/browser/WebAutomationDriver.java");
    String driverSrc = new String(Files.readAllBytes(driverFile.toPath()), StandardCharsets.UTF_8);
    assertTrue(driverSrc.contains("MotionEvent.TOOL_TYPE_FINGER"));
    assertTrue(driverSrc.contains("InputDevice.SOURCE_TOUCHSCREEN"));
    assertTrue(driverSrc.contains("hardware_trusted_flash"));
    assertTrue(driverSrc.contains("jsDragAsync"));

    // 5. fp_stealth.js Xray-safe documentElement identity contract
    File stealthFile = resolveGeckoAppFile("src/main/assets/extensions/veil-proxy-router/fp_stealth.js");
    String stealthSrc = new String(Files.readAllBytes(stealthFile.toPath()), StandardCharsets.UTF_8);
    assertTrue("fp_stealth.js must unwrap Xray wrappers via isDocElement for clientWidth/Height",
        stealthSrc.contains("function isDocElement(") && stealthSrc.contains("el.wrappedJSObject || el"));
  }

  @Test
  public void beta28DragThreadSafetyAndDirectCssContracts() throws Exception {
    assertTrue(BuildInfo.VERSION_CODE >= 20029);

    File driverFile = resolveGeckoAppFile("src/main/java/com/acid/browser/WebAutomationDriver.java");
    String driverSrc = new String(Files.readAllBytes(driverFile.toPath()), StandardCharsets.UTF_8);

    // 1. getSafeWebViewScale must guard MainLooper and post to mMainHandler when off-thread
    int scaleStart = driverSrc.indexOf("private float getSafeWebViewScale(");
    int scaleEnd = driverSrc.indexOf("private int getDisplayWidthPx(");
    assertTrue(scaleStart > 0 && scaleEnd > scaleStart);
    String scaleSrc = driverSrc.substring(scaleStart, scaleEnd);
    assertTrue("getSafeWebViewScale must check isMainLooper()", scaleSrc.contains("isMainLooper()"));
    assertTrue("getSafeWebViewScale must dispatch off-thread calls via mMainHandler.post",
        scaleSrc.contains("mMainHandler.post(") && scaleSrc.contains("CountDownLatch"));
    assertTrue("getSafeWebViewScale must fall back to getDisplayDensity()",
        scaleSrc.contains("getDisplayDensity()"));

    // 2. dragCoordinateSync background branch must never touch bgTab.webView when bgTab.usingGecko == true
    int dragStart = driverSrc.indexOf("public JSONObject dragCoordinateSync(");
    int dragBodyMid = driverSrc.indexOf("final AtomicReference<View> targetViewRef", dragStart);
    assertTrue(dragStart > 0 && dragBodyMid > dragStart);
    String bgDragSrc = driverSrc.substring(dragStart, dragBodyMid);
    assertTrue("dragCoordinateSync bg branch must bypass bgTab.webView when bgTab.usingGecko",
        bgDragSrc.contains("bgTab.usingGecko") && bgDragSrc.contains("getDisplayDensity()"));

    // 3. Background coord_space="css" (!trusted) must direct-pass CSS coordinates to jsDragAsync
    int resolveDragStart = driverSrc.indexOf("private JSONObject resolveAndExecuteDragInternal(");
    int resolveDragEnd = driverSrc.indexOf("public ScreenshotCaptureHelper.CaptureResult captureScreenshotSync(", resolveDragStart);
    assertTrue(resolveDragStart > 0 && resolveDragEnd > resolveDragStart);
    String resolveDragSrc = driverSrc.substring(resolveDragStart, resolveDragEnd);
    assertTrue("resolveAndExecuteDragInternal must route background css drag directly to dragBackgroundCssSync",
        resolveDragSrc.contains("\"css\".equals(space) && !isEffectiveTargetTabActive()")
            && resolveDragSrc.contains("dragBackgroundCssSync(fromX, fromY, toX, toY, durationMs)"));

    int bgCssStart = driverSrc.indexOf("private JSONObject dragBackgroundCssSync(");
    assertTrue(bgCssStart > 0 && bgCssStart < resolveDragStart);
    String bgCssSrc = driverSrc.substring(bgCssStart, resolveDragStart);
    assertTrue("dragBackgroundCssSync must invoke jsDragAsync directly without /sc division",
        bgCssSrc.contains("window.__acidBridge.jsDragAsync(")
            && !bgCssSrc.contains("/sc")
            && !bgCssSrc.contains("getSafeWebViewScale"));

    // 4. Runtime smoke check: background Gecko tab untrusted drag (css & view) never touches WebView
    BrowserController.TabSession bgGeckoTab = new BrowserController.TabSession(3, null, "c3");
    bgGeckoTab.usingGecko = true;
    bgGeckoTab.url = "https://example.com";
    BrowserController.TabSession fgTab = new BrowserController.TabSession(1, null, "default");
    fgTab.usingGecko = true;
    WebAutomationDriver bgDriver = new WebAutomationDriver(null, new WebAutomationDriver.AutomationHost() {
      @Override public BrowserController.TabSession getActiveTab() { return fgTab; }
      @Override public BrowserController.TabSession getTargetTab() { return bgGeckoTab; }
      @Override public boolean isTargetTabActive() { return false; }
      @Override public AgentOverlayView getOverlayView() { return null; }
      @Override public UserscriptManager getUserscriptManager() { return null; }
      @Override public void loadUrl(String url) {}
      @Override public void emitLog(String log) {}
      @Override public boolean isSomEnabled() { return false; }
      @Override public boolean isDesktopMode() { return false; }
      @Override public int getBlockedDeepLinksCount() { return 0; }
      @Override public String getLastBlockedDeepLink() { return ""; }
      @Override public int getTriggeredDownloadsCount() { return 0; }
      @Override public String getLastTriggeredDownloadInfo() { return ""; }
    });
    JSONObject cssBgRes = bgDriver.dragWithOptionsSync(120, 240, 340, 240, "css", 500L, false);
    assertNotNull(cssBgRes);
    assertFalse(cssBgRes.optBoolean("ok", true));
    assertEquals("css", cssBgRes.optString("coordSpace"));
    assertEquals("GECKO_JS_BRIDGE_UNAVAILABLE", cssBgRes.optString("error"));

    JSONObject viewBgRes = bgDriver.dragWithOptionsSync(120, 240, 340, 240, "view", 500L, false);
    assertNotNull(viewBgRes);
    assertFalse(viewBgRes.optBoolean("ok", true));
    assertEquals("view", viewBgRes.optString("coordSpace"));
    assertEquals("GECKO_JS_BRIDGE_UNAVAILABLE", viewBgRes.optString("error"));
  }

  private static void deleteDirRecursive(File dir) {
    if (dir == null || !dir.exists()) return;
    File[] children = dir.listFiles();
    if (children != null) {
      for (File c : children) {
        deleteDirRecursive(c);
      }
    }
    dir.delete();
  }

  private static byte[] buildUnmaskedServerFrame(boolean fin, int opcode, byte[] payload) {
    int len = payload.length;
    int hdrLen = len < 126 ? 2 : 4;
    byte[] out = new byte[hdrLen + len];
    out[0] = (byte) ((fin ? 0x80 : 0x00) | (opcode & 0x0F));
    if (len < 126) {
      out[1] = (byte) len;
    } else {
      out[1] = 126;
      out[2] = (byte) ((len >>> 8) & 0xFF);
      out[3] = (byte) (len & 0xFF);
    }
    System.arraycopy(payload, 0, out, hdrLen, len);
    return out;
  }

  private static File resolveGeckoAppFile(String relativeToApp) {
    String[] prefixes = new String[] {"", "app/", "gecko-app/app/"};
    for (String prefix : prefixes) {
      File candidate = new File(prefix + relativeToApp);
      if (candidate.isFile()) {
        return candidate;
      }
    }
    throw new AssertionError("Cannot locate " + relativeToApp + " from " + new File(".").getAbsolutePath());
  }
}

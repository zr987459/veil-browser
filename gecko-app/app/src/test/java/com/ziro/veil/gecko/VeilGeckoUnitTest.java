package com.ziro.veil.gecko;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.acid.browser.BrowserDataStore;
import com.acid.browser.NetscapeBookmarkCodec;
import com.acid.browser.TabBackNavigationPolicy;
import com.acid.browser.VeilContainerManager;
import com.acid.browser.VeilCookieManager;
import com.acid.browser.VeilKeepAliveManager;
import com.acid.browser.VeilMihomoEngine;
import com.acid.browser.VeilProxySubscriptionManager;
import com.acid.browser.VeilProxyTunnel;
import com.acid.browser.VeilSitePrivacyManager;
import com.acid.browser.WebAppShortcutManager;
import com.acid.browser.download.DownloadCoordinator;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    assertEquals("veil_us_work", VeilGeckoRuntime.contextIdForContainer("us_work"));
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

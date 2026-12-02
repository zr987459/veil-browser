"use strict";

(function () {
  if (window.__veilReflowZoomLoaded) return;
  window.__veilReflowZoomLoaded = true;

  const VP_ID = "__veil_vp";
  const CSS_ID = "__veil_zoom_css";
  const DESKTOP_ATTR = "data-acid-viewport";

  let currentPercent = 100;
  let currentVpContent = null;
  let currentOverflowCss = "";
  let hasLiveApply = false;
  let resetTimer = null;
  let applying = false;
  let obsWindowStart = 0;
  let obsCount = 0;
  let observer = null;

  function getEligibleHost() {
    try {
      const proto = String(location.protocol || "").toLowerCase();
      if (proto !== "http:" && proto !== "https:") return "";
      return String(location.hostname || "").trim().toLowerCase();
    } catch (e) {
      return "";
    }
  }

  function isOriginalViewportMeta(el) {
    if (!el || el.nodeName !== "META") return false;
    if (el.id === VP_ID) return false;
    if (el.getAttribute && el.getAttribute(DESKTOP_ATTR) === "desktop") return false;
    const name = el.getAttribute && el.getAttribute("name");
    return typeof name === "string" && name.toLowerCase() === "viewport";
  }

  function removeIfPresent(id) {
    const el = document.getElementById(id);
    if (el && el.parentNode) {
      el.parentNode.removeChild(el);
    }
    return el;
  }

  function collectKeepTokens(origContent) {
    if (!origContent) return [];
    return origContent
      .split(",")
      .map((x) => x.trim())
      .filter((x) => {
        const k = x.split("=")[0].trim().toLowerCase();
        return k === "viewport-fit" || k === "interactive-widget";
      });
  }

  function findOriginalViewportMeta(container, mine) {
    if (!container || !container.querySelectorAll) return null;
    const ms = container.querySelectorAll('meta[name="viewport"]');
    let orig = null;
    for (let i = 0; i < ms.length; i++) {
      if (ms[i] !== mine && ms[i].getAttribute(DESKTOP_ATTR) !== "desktop") {
        orig = ms[i];
      }
    }
    return orig;
  }

  function applyZoom(force) {
    if (applying) return;
    applying = true;
    try {
      const d = document;
      const h = d.head || d.getElementsByTagName("head")[0] || d.documentElement;
      if (!h) return;

      if (resetTimer) {
        clearTimeout(resetTimer);
        resetTimer = null;
      }

      const mine = d.getElementById(VP_ID);
      const st = d.getElementById(CSS_ID);

      if (currentPercent === 100 || !currentVpContent) {
        window.__veilZoomVp = null;
        window.__veilZoomStyle = null;
        if (st && st.parentNode) {
          st.parentNode.removeChild(st);
        }

        const orig = findOriginalViewportMeta(h, mine);
        const oc = orig ? (orig.getAttribute("content") || "") : "";
        const vv = window.visualViewport;
        const stuck = !!(
          vv &&
          Math.abs(vv.scale - 1) > 0.06 &&
          (mine || (orig && /device-width/i.test(oc)))
        );
        if (stuck) {
          const keep = collectKeepTokens(oc);
          let rst = "width=device-width,initial-scale=1.0001,minimum-scale=1.0001,maximum-scale=1.0001";
          if (keep.length) rst += "," + keep.join(",");
          const m = mine || d.createElement("meta");
          m.id = VP_ID;
          m.setAttribute("name", "viewport");
          m.setAttribute("content", rst);
          if (m.parentNode !== h) {
            if (m.parentNode) m.parentNode.removeChild(m);
            h.appendChild(m);
          }
          void (d.documentElement && d.documentElement.offsetWidth);
          resetTimer = setTimeout(() => {
            resetTimer = null;
            if (currentPercent === 100 && !currentVpContent) {
              removeIfPresent(VP_ID);
            }
          }, 60);
        } else if (mine && mine.parentNode) {
          mine.parentNode.removeChild(mine);
        }
        return;
      }

      const ms = h.querySelectorAll('meta[name="viewport"]');
      let orig = null;
      for (let i = 0; i < ms.length; i++) {
        if (ms[i] !== mine && ms[i].getAttribute(DESKTOP_ATTR) !== "desktop") {
          orig = ms[i];
        }
      }
      const oc = orig ? (orig.getAttribute("content") || "") : "width=device-width, initial-scale=1";
      let targetContent = currentVpContent;
      const keep = collectKeepTokens(oc);
      if (keep.length) {
        targetContent = targetContent + "," + keep.join(",");
      }

      window.__veilZoomVp = targetContent;
      window.__veilZoomStyle = currentOverflowCss || null;

      let vpMeta = mine;
      if (!vpMeta) {
        vpMeta = d.createElement("meta");
        vpMeta.id = VP_ID;
        vpMeta.setAttribute("name", "viewport");
      }
      if (vpMeta.getAttribute("content") !== targetContent) {
        vpMeta.setAttribute("content", targetContent);
      }
      const isLastMetaInHead =
        vpMeta.parentNode === h && ms.length > 0 && ms[ms.length - 1] === vpMeta;
      if (vpMeta.parentNode !== h || !isLastMetaInHead || force) {
        if (vpMeta.parentNode) vpMeta.parentNode.removeChild(vpMeta);
        h.appendChild(vpMeta);
      }

      if (currentOverflowCss) {
        let styleEl = st;
        if (!styleEl) {
          styleEl = d.createElement("style");
          styleEl.id = CSS_ID;
          h.appendChild(styleEl);
        } else if (styleEl.parentNode !== h) {
          if (styleEl.parentNode) styleEl.parentNode.removeChild(styleEl);
          h.appendChild(styleEl);
        }
        if (styleEl.textContent !== currentOverflowCss) {
          styleEl.textContent = currentOverflowCss;
        }
      } else if (st && st.parentNode) {
        st.parentNode.removeChild(st);
      }
    } catch (e) {
    } finally {
      applying = false;
    }
  }

  function ensureObserver() {
    if (observer || typeof MutationObserver !== "function") return;
    const root = document.documentElement || document;
    if (!root) return;
    observer = new MutationObserver((list) => {
      if (currentPercent === 100 || !currentVpContent || applying) return;
      let hit = false;
      for (let i = 0; i < list.length; i++) {
        const m = list[i];
        if (m.type === "attributes") {
          if (isOriginalViewportMeta(m.target)) {
            hit = true;
            break;
          }
        } else if (m.addedNodes && m.addedNodes.length > 0) {
          for (let j = 0; j < m.addedNodes.length; j++) {
            const a = m.addedNodes[j];
            if (!a) continue;
            if (a.id === VP_ID || a.id === CSS_ID) continue;
            if (a.nodeName === "HEAD" || isOriginalViewportMeta(a)) {
              hit = true;
              break;
            }
            if (a.querySelector && a.querySelector('meta[name="viewport"]')) {
              hit = true;
              break;
            }
          }
          if (hit) break;
        }
      }
      if (!hit) return;
      const now = Date.now();
      if (now - obsWindowStart > 1000) {
        obsWindowStart = now;
        obsCount = 0;
      }
      if (++obsCount > 20) return;
      applyZoom(true);
    });
    observer.observe(root, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["content", "name"]
    });
  }

  function handleZoomPayload(msg) {
    if (!msg || typeof msg !== "object") return;
    const pct = typeof msg.percent === "number" ? msg.percent : 100;
    if (pct === 100 || !msg.viewportContent) {
      currentPercent = 100;
      currentVpContent = null;
      currentOverflowCss = "";
    } else {
      currentPercent = pct;
      currentVpContent = String(msg.viewportContent);
      currentOverflowCss = msg.overflowCss ? String(msg.overflowCss) : "";
    }
    ensureObserver();
    applyZoom(false);
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    browser.runtime.onMessage.addListener((msg) => {
      if (msg && msg.type === "veil_apply_zoom") {
        hasLiveApply = true;
        handleZoomPayload(msg);
      }
    });
  }

  const host = getEligibleHost();
  if (host && typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
    ensureObserver();
    Promise.resolve(browser.runtime.sendMessage({ type: "veil_get_zoom", host }))
      .then((resp) => {
        if (!hasLiveApply && resp && typeof resp === "object" && resp.percent && resp.percent !== 100 && resp.viewportContent) {
          handleZoomPayload(resp);
        }
      })
      .catch(() => {});
  }

  if (document.readyState === "loading") {
    document.addEventListener(
      "DOMContentLoaded",
      () => {
        if (currentPercent !== 100 && currentVpContent) {
          applyZoom(true);
        }
      },
      { once: true }
    );
  }
})();

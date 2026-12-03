"use strict";

(function () {
  if (window.__veilGeckoAutomationLoaded) return;
  window.__veilGeckoAutomationLoaded = true;

  const isTopFrame = (() => {
    try {
      return window === window.top;
    } catch (e) {
      return false;
    }
  })();

  let frameRefMap = Object.create(null);
  const __veilUnwrap = (el) => (el && el.wrappedJSObject) || el;
  try {
    if (typeof globalThis !== "undefined") {
      globalThis.__veilUnwrap = __veilUnwrap;
    }
  } catch (e) {}

  function sendFrameHello() {
    try {
      if (typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
        Promise.resolve(
          browser.runtime.sendMessage({
            type: "veil_frame_hello",
            url: String(location.href || ""),
            isTop: isTopFrame,
            title: String(document.title || "")
          })
        ).catch(() => {});
      }
    } catch (e) {}
  }

  function sendFrameBye() {
    try {
      if (typeof browser !== "undefined" && browser.runtime && browser.runtime.sendMessage) {
        Promise.resolve(
          browser.runtime.sendMessage({
            type: "veil_frame_bye",
            url: String(location.href || ""),
            isTop: isTopFrame
          })
        ).catch(() => {});
      }
    } catch (e) {}
  }

  sendFrameHello();
  try {
    window.addEventListener("pageshow", sendFrameHello, { passive: true });
    window.addEventListener("DOMContentLoaded", sendFrameHello, { once: true, passive: true });
    window.addEventListener("pagehide", sendFrameBye, { passive: true });
  } catch (e) {}

  function cleanText(str, maxLen) {
    if (!str) return "";
    const s = String(str).replace(/\s+/g, " ").trim();
    if (maxLen && s.length > maxLen) {
      return s.slice(0, maxLen) + "…";
    }
    return s;
  }

  function isSensitiveInput(el) {
    if (!el || !el.tagName) return false;
    if (el.tagName.toLowerCase() !== "input") return false;
    const type = String(el.type || "").toLowerCase();
    const name = String(el.name || el.id || "").toLowerCase();
    const auto = String((el.getAttribute && el.getAttribute("autocomplete")) || "").toLowerCase();
    return (
      type === "password" ||
      auto.includes("password") ||
      auto.includes("cc-") ||
      name.includes("password") ||
      name.includes("passwd") ||
      name.includes("cvv")
    );
  }

  function extractLabel(el) {
    if (!el) return "";
    const aria =
      (el.getAttribute &&
        (el.getAttribute("aria-label") ||
          el.getAttribute("title") ||
          el.getAttribute("placeholder") ||
          el.getAttribute("alt"))) ||
      "";
    let lbl = "";
    try {
      if (el.labels && el.labels.length > 0) {
        lbl = cleanText(el.labels[0].textContent || "", 70);
      } else if (el.id && document.querySelector) {
        const l = document.querySelector('label[for="' + String(el.id).replace(/"/g, '\\"') + '"]');
        if (l) lbl = cleanText(l.textContent || "", 70);
      }
    } catch (e) {}
    const tag = (el.tagName || "").toLowerCase();
    const inner = tag === "select" ? "" : cleanText(el.innerText || el.textContent || "", 80);
    const primary = inner || lbl || aria || el.name || el.id || "";
    if (primary && aria && primary !== aria && !primary.includes(aria)) {
      return cleanText(primary + " (" + aria + ")", 90);
    }
    return cleanText(primary, 80);
  }

  function isVisibleElement(el) {
    if (!el || !el.getBoundingClientRect) return false;
    try {
      const style = window.getComputedStyle(el);
      if (!style) return false;
      if (style.display === "none" || style.visibility === "hidden" || style.visibility === "collapse") {
        return false;
      }
      if (parseFloat(style.opacity) <= 0.02) return false;
      const rect = el.getBoundingClientRect();
      return rect.width >= 4 && rect.height >= 4;
    } catch (e) {
      return false;
    }
  }

  function handleEval(msg) {
    const code = msg && typeof msg.code === "string" ? msg.code : "";
    try {
      if (typeof globalThis !== "undefined" && typeof globalThis.__veilUnwrap !== "function") {
        globalThis.__veilUnwrap = __veilUnwrap;
      }
    } catch (e) {}
    try {
      const val = (0, eval)(code);
      let rawResult = "";
      if (val === undefined || val === null) {
        rawResult = "";
      } else if (typeof val === "string") {
        rawResult = val;
      } else if (typeof val === "number" || typeof val === "boolean") {
        rawResult = String(val);
      } else {
        try {
          const j = JSON.stringify(val);
          rawResult = j === undefined ? "" : j;
        } catch (serErr) {
          rawResult = String(val);
        }
      }
      return { ok: true, rawResult };
    } catch (err) {
      if (err && err.name === "SyntaxError") {
        // Match WebView.evaluateJavascript parse-time rejection (returns null -> empty string)
        // so JsEvalShaper candidate probing in evaluateJsAsync works identically.
        return { ok: true, rawResult: "", syntaxError: String(err.message || err) };
      }
      return {
        ok: false,
        error: "JS_EVAL_ERROR",
        message: (err && err.name ? err.name + ": " : "") + String((err && err.message) || err)
      };
    }
  }

  function handleFrameObserve(msg) {
    const frameId = msg && typeof msg.frameId === "number" ? msg.frameId : 0;
    const prefix = frameId > 0 ? "f" + frameId + ":" : "";
    const offset = msg && typeof msg.offset === "number" && msg.offset > 0 ? Math.floor(msg.offset) : 0;
    if (offset === 0) {
      frameRefMap = Object.create(null);
    }

    if (!document.body) {
      return {
        ok: true,
        frameId,
        url: String(location.href || ""),
        title: String(document.title || ""),
        elements: [],
        text: ""
      };
    }

    const selector =
      'a, button, input, select, textarea, [role="button"], [role="link"], [role="radio"], [role="checkbox"], [role="combobox"], [role="textbox"], [role="option"], [role="tab"], [onclick], label';
    let nodes = [];
    try {
      nodes = document.querySelectorAll(selector);
    } catch (e) {
      nodes = [];
    }

    const elements = [];
    let count = 0;
    const maxItems = 60;
    for (let i = 0; i < nodes.length && count < maxItems; i++) {
      const el = nodes[i];
      if (!el || !el.tagName) continue;
      const tag = el.tagName.toLowerCase();
      if (tag === "input" && String(el.type || "").toLowerCase() === "hidden") continue;
      if (tag === "label" && el.control && isVisibleElement(el.control)) continue;
      if (!isVisibleElement(el)) continue;

      count++;
      const localRef = "e" + count;
      frameRefMap[localRef] = el;
      const fullRef = prefix + localRef;

      const role = String((el.getAttribute && el.getAttribute("role")) || tag).toLowerCase();
      const inputType = tag === "input" ? String(el.type || "text").toLowerCase() : undefined;
      const label = extractLabel(el);
      const disabled = !!el.disabled || (el.getAttribute && el.getAttribute("aria-disabled") === "true");
      const checked =
        tag === "input" && (inputType === "checkbox" || inputType === "radio") ? !!el.checked : undefined;

      let value;
      if (tag === "input" || tag === "textarea" || tag === "select") {
        value = isSensitiveInput(el) ? "***" : cleanText(el.value || "", 60);
      } else if (el.isContentEditable) {
        value = cleanText(el.innerText || el.textContent || "", 60);
      }

      let options;
      if (tag === "select" && el.options) {
        options = [];
        for (let k = 0; k < Math.min(el.options.length, 15); k++) {
          options.push(cleanText(el.options[k].value + ":" + el.options[k].text, 40));
        }
      }

      elements.push({
        ref: fullRef,
        frameId,
        tag,
        role,
        type: inputType,
        label,
        value,
        checked,
        disabled: disabled || undefined,
        options
      });
    }

    const bodyText = cleanText(document.body.innerText || document.body.textContent || "", 400);
    return {
      ok: true,
      frameId,
      url: String(location.href || ""),
      title: String(document.title || ""),
      elements,
      text: bodyText
    };
  }

  function resolveFrameTarget(msg) {
    let ref = msg && msg.ref ? String(msg.ref).trim() : "";
    if (ref) {
      const m = ref.match(/^f\d+:(e\d+)$/);
      const localRef = m ? m[1] : ref;
      const el = frameRefMap[localRef];
      if (el && el.isConnected) {
        return { ok: true, el, ref };
      }
    }
    const selector = msg && msg.selector ? String(msg.selector).trim() : "";
    if (selector && document.querySelector) {
      try {
        const el = document.querySelector(selector);
        if (el && el.isConnected) {
          return { ok: true, el, ref: ref || selector };
        }
      } catch (e) {}
    }
    const text = msg && msg.text ? String(msg.text).trim() : "";
    if (text && document.querySelectorAll) {
      const exact = !!(msg && msg.exact);
      const candidates = document.querySelectorAll(
        'button, a, input, select, textarea, label, [role="button"], [role="radio"], [role="checkbox"], [role="link"]'
      );
      let partial = null;
      for (let i = 0; i < candidates.length; i++) {
        const c = candidates[i];
        if (!isVisibleElement(c)) continue;
        const lbl = extractLabel(c);
        if (lbl === text) return { ok: true, el: c, ref: ref || text };
        if (!exact && lbl && lbl.includes(text) && !partial) partial = c;
      }
      if (partial) return { ok: true, el: partial, ref: ref || text };
    }
    return { ok: false, error: "ELEMENT_NOT_FOUND", message: "Target element not found in iframe" };
  }

  function setFrameFieldValue(el, text, clear) {
    const tag = (el.tagName || "").toLowerCase();
    const finalText = clear === false ? String(el.value || "") + String(text) : String(text);
    if (tag === "input" || tag === "textarea") {
      const ctorName = tag === "textarea" ? "HTMLTextAreaElement" : "HTMLInputElement";
      const ctor = window[ctorName];
      const desc = ctor && ctor.prototype ? Object.getOwnPropertyDescriptor(ctor.prototype, "value") : null;
      const prev = el.value;
      try {
        el.focus();
      } catch (e) {}
      try {
        el.dispatchEvent(
          new InputEvent("beforeinput", {
            bubbles: true,
            cancelable: true,
            inputType: clear === false ? "insertText" : "insertReplacementText",
            data: finalText
          })
        );
      } catch (e) {}
      try {
        if (desc && desc.set) desc.set.call(el, finalText);
        else el.value = finalText;
      } catch (e) {
        el.value = finalText;
      }
      const rawEl = el.wrappedJSObject || el;
      if (rawEl && rawEl._valueTracker && typeof rawEl._valueTracker.setValue === "function") {
        try {
          rawEl._valueTracker.setValue(prev);
        } catch (e) {}
      }
      el.dispatchEvent(new Event("input", { bubbles: true, cancelable: true }));
      el.dispatchEvent(new Event("change", { bubbles: true, cancelable: true }));
      return true;
    }
    if (el.isContentEditable || el.getAttribute("contenteditable") === "true") {
      try {
        el.focus();
      } catch (e) {}
      el.innerText = finalText;
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
      return true;
    }
    return false;
  }

  function dispatchKeyPressOnElement(el, keyName) {
    const keyMap = {
      Enter: { key: "Enter", code: "Enter", keyCode: 13 },
      Tab: { key: "Tab", code: "Tab", keyCode: 9 },
      Escape: { key: "Escape", code: "Escape", keyCode: 27 },
      Backspace: { key: "Backspace", code: "Backspace", keyCode: 8 },
      ArrowDown: { key: "ArrowDown", code: "ArrowDown", keyCode: 40 },
      ArrowUp: { key: "ArrowUp", code: "ArrowUp", keyCode: 38 }
    };
    const info = keyMap[keyName] || { key: keyName, code: keyName, keyCode: 0 };
    const opts = {
      key: info.key,
      code: info.code,
      keyCode: info.keyCode,
      which: info.keyCode,
      bubbles: true,
      cancelable: true
    };
    const kd = el.dispatchEvent(new KeyboardEvent("keydown", opts));
    if (keyName === "Enter") {
      el.dispatchEvent(new KeyboardEvent("keypress", opts));
    }
    el.dispatchEvent(new KeyboardEvent("keyup", opts));
    let submitted = false;
    if (keyName === "Enter" && kd && el.form) {
      try {
        if (typeof el.form.requestSubmit === "function") el.form.requestSubmit();
        else el.form.submit();
        submitted = true;
      } catch (e) {}
    }
    return submitted;
  }

  function handleFrameAct(msg) {
    const action = String((msg && msg.action) || "").toLowerCase().trim();
    const frameId = msg && typeof msg.frameId === "number" ? msg.frameId : 0;

    if (action === "scroll") {
      const dir = String((msg && msg.direction) || "down").toLowerCase();
      const amount = typeof (msg && msg.amount) === "number" ? msg.amount : 0.75;
      const vh = window.innerHeight || 400;
      if (dir === "top") window.scrollTo(0, 0);
      else if (dir === "bottom") window.scrollTo(0, document.body ? document.body.scrollHeight : 99999);
      else if (dir === "up") window.scrollBy(0, -Math.round(vh * amount));
      else window.scrollBy(0, Math.round(vh * amount));
      return { ok: true, frameId, action: "scroll", scrollY: Math.round(window.scrollY || 0) };
    }

    if (action === "press") {
      const target = (msg && (msg.ref || msg.selector || msg.text)) ? resolveFrameTarget(msg) : null;
      const el = (target && target.ok && target.el) || document.activeElement || document.body || document.documentElement;
      if (!el) return { ok: false, error: "NO_ACTIVE_ELEMENT" };
      const keyName = String((msg && msg.key) || "Enter");
      const submitted = dispatchKeyPressOnElement(el, keyName);
      return { ok: true, frameId, action: "press", key: keyName, submitted };
    }

    const resolved = resolveFrameTarget(msg);
    if (!resolved.ok) return resolved;
    const el = resolved.el;
    const tag = (el.tagName || "").toLowerCase();

    if (action === "click") {
      try {
        el.scrollIntoView({ block: "center", inline: "center", behavior: "instant" });
      } catch (e) {}
      const rect = el.getBoundingClientRect();
      const cx = rect.left + rect.width / 2;
      const cy = rect.top + rect.height / 2;
      const evOpts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy };
      try { el.dispatchEvent(new PointerEvent("pointerdown", evOpts)); } catch (e) {}
      try { el.dispatchEvent(new MouseEvent("mousedown", evOpts)); } catch (e) {}
      try { el.focus(); } catch (e) {}
      try { el.dispatchEvent(new PointerEvent("pointerup", evOpts)); } catch (e) {}
      try { el.dispatchEvent(new MouseEvent("mouseup", evOpts)); } catch (e) {}
      try { el.click(); } catch (e) { el.dispatchEvent(new MouseEvent("click", evOpts)); }
      try {
        const isEditable =
          tag === "textarea" ||
          (tag === "input" && !["radio", "checkbox", "button", "submit", "reset", "file", "image", "range", "color"].includes(String(el.type || "text").toLowerCase())) ||
          !!el.isContentEditable;
        if (!isEditable && typeof window.getSelection === "function") {
          const sel = window.getSelection();
          if (sel && !sel.isCollapsed && String(sel).length > 0) {
            sel.removeAllRanges();
          }
        }
      } catch (e) {}
      return {
        ok: true,
        frameId,
        ref: resolved.ref,
        action: "click",
        tag,
        label: extractLabel(el),
        checked: tag === "input" && (el.type === "checkbox" || el.type === "radio") ? !!el.checked : undefined
      };
    }

    if (action === "fill") {
      if (el.disabled || el.readOnly) {
        return { ok: false, error: el.disabled ? "ELEMENT_DISABLED" : "ELEMENT_READONLY", ref: resolved.ref };
      }
      const val = msg && (msg.value !== undefined ? msg.value : msg.text);
      const textVal = val !== undefined ? String(val) : "";
      const clear = !(msg && msg.clear === false);
      const ok = setFrameFieldValue(el, textVal, clear);
      if (!ok) return { ok: false, error: "NOT_EDITABLE", ref: resolved.ref };
      if (msg && msg.submit) {
        dispatchKeyPressOnElement(el, "Enter");
      }
      const actual = tag === "input" || tag === "textarea" ? String(el.value || "") : String(el.innerText || "");
      return {
        ok: true,
        frameId,
        ref: resolved.ref,
        action: "fill",
        value: isSensitiveInput(el) ? "***" : actual,
        verified: true
      };
    }

    if (action === "select") {
      if (tag !== "select") return { ok: false, error: "NOT_SELECT_ELEMENT", ref: resolved.ref };
      const want = String((msg && (msg.value !== undefined ? msg.value : msg.text)) || "").trim();
      let idx = -1;
      for (let i = 0; i < el.options.length; i++) {
        const opt = el.options[i];
        if (opt.value === want || String(opt.text || "").trim() === want || String(i) === want) {
          idx = i;
          break;
        }
      }
      if (idx < 0) return { ok: false, error: "OPTION_NOT_FOUND", target: want };
      el.selectedIndex = idx;
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
      return {
        ok: true,
        frameId,
        ref: resolved.ref,
        action: "select",
        selectedValue: el.options[idx].value,
        selectedText: el.options[idx].text
      };
    }

    return { ok: false, error: "UNSUPPORTED_FRAME_ACTION", action };
  }

  if (typeof browser !== "undefined" && browser.runtime && browser.runtime.onMessage) {
    browser.runtime.onMessage.addListener((msg) => {
      if (!msg || typeof msg !== "object") return undefined;
      if (msg.type === "veil_eval") {
        return Promise.resolve(handleEval(msg));
      }
      if (msg.type === "veil_frame_observe") {
        return Promise.resolve(handleFrameObserve(msg));
      }
      if (msg.type === "veil_frame_act") {
        return Promise.resolve(handleFrameAct(msg));
      }
      return undefined;
    });
  }
})();

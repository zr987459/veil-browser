/**
 * Acid-browser In-Page Agent Bridge Runtime (v0.1.0)
 * Combines DOM semantic distillation, Set-of-Marks (SoM) overlay,
 * anti-occlusion top-element verification, React/Vue-safe form filling,
 * and Desktop/Mobile viewport spoofing.
 */
(function () {
    if (window.__acidBridge && window.__acidBridge.__initialized) {
        return;
    }

    const SOM_OVERLAY_ID = '__acid_som_overlay__';
    let refMap = {};
    let refMetaMap = {};
    let lastObserveSignature = '';
    let lastObserveUrl = '';
    let lastObserveScope = '';
    let documentRevision = 1;
    let lastMutationTime = Date.now();
    let somEnabled = false;
    let desktopSpoofEnabled = false;
    let viewportObserver = null;

    // 3. Track DOM mutations for postcondition verification and DOM quiet checks
    try {
        const mutObserver = new MutationObserver(function (mutations) {
            let hasExternalChange = false;
            for (let i = 0; i < mutations.length; i++) {
                const m = mutations[i];
                const target = m.target;
                if (target) {
                    if (target.id === SOM_OVERLAY_ID || (target.closest && target.closest('#' + SOM_OVERLAY_ID))) continue;
                    if (target.getAttribute && target.getAttribute('data-acid-internal') === 'true') continue;
                }
                if (m.addedNodes && m.addedNodes.length > 0) {
                    let allInternal = true;
                    for (let j = 0; j < m.addedNodes.length; j++) {
                        const n = m.addedNodes[j];
                        if (!n.getAttribute || n.getAttribute('data-acid-internal') !== 'true') {
                            allInternal = false;
                            break;
                        }
                    }
                    if (allInternal) continue;
                }
                if (m.removedNodes && m.removedNodes.length > 0) {
                    let allRemovedInternal = true;
                    for (let j = 0; j < m.removedNodes.length; j++) {
                        const n = m.removedNodes[j];
                        if (n.id !== SOM_OVERLAY_ID && (!n.getAttribute || n.getAttribute('data-acid-internal') !== 'true')) {
                            allRemovedInternal = false;
                            break;
                        }
                    }
                    if (allRemovedInternal) continue;
                }
                hasExternalChange = true;
                break;
            }
            if (hasExternalChange) {
                documentRevision++;
                lastMutationTime = Date.now();
            }
        });
        if (document.documentElement) {
            mutObserver.observe(document.documentElement, {
                childList: true,
                subtree: true,
                attributes: true,
                characterData: true
            });
        }
    } catch (e) {}

    // 4. Desktop Mode Viewport & Hardware Fingerprint Spoofer
    function enforceDesktopViewport(enable) {
        desktopSpoofEnabled = !!enable;
        if (!desktopSpoofEnabled) {
            if (viewportObserver) {
                viewportObserver.disconnect();
                viewportObserver = null;
            }
            if (window.__acid_desktop_observer) {
                try { window.__acid_desktop_observer.disconnect(); } catch (e) {}
                window.__acid_desktop_observer = null;
            }
            const desktopMetas = document.querySelectorAll('meta[data-acid-viewport="desktop"]');
            desktopMetas.forEach((m) => m.remove());
            if (!document.querySelector('meta[name="viewport"]')) {
                const head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
                if (head) {
                    const meta = document.createElement('meta');
                    meta.name = 'viewport';
                    meta.content = 'width=device-width, initial-scale=1.0, user-scalable=yes';
                    head.appendChild(meta);
                }
            }
            return { ok: true, mode: 'mobile' };
        }

        function lockViewportMeta() {
            if (window.__veilZoomVp) return;
            const head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
            if (!head) return;
            const targetContent = 'width=1280, initial-scale=0.32, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes';
            const metas = document.querySelectorAll('meta[name="viewport"]');
            let alreadyLocked = false;
            metas.forEach((m) => {
                if (m.id === '__veil_vp') return;
                if (m.getAttribute('data-acid-viewport') === 'desktop' && m.content === targetContent) {
                    alreadyLocked = true;
                } else {
                    m.remove();
                }
            });
            if (!alreadyLocked) {
                const meta = document.createElement('meta');
                meta.name = 'viewport';
                meta.content = targetContent;
                meta.setAttribute('data-acid-viewport', 'desktop');
                head.insertBefore(meta, head.firstChild);
            }
        }

        lockViewportMeta();
        if (!window.__acid_desktop_observer) {
            const head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
            if (head) {
                viewportObserver = new MutationObserver(() => {
                    if (desktopSpoofEnabled && !window.__veilZoomVp) lockViewportMeta();
                });
                window.__acid_desktop_observer = viewportObserver;
                viewportObserver.observe(head, { childList: true, subtree: false });
            }
        }
        return { ok: true, mode: 'desktop' };
    }

    // 5. Element Visibility & Top-Layer Anti-Occlusion Filter
    const INTERACTIVE_TAGS = new Set([
        'a', 'button', 'input', 'select', 'textarea', 'summary', 'details'
    ]);
    const INTERACTIVE_ROLES = new Set([
        'button', 'link', 'textbox', 'searchbox', 'combobox', 'listbox',
        'option', 'checkbox', 'radio', 'switch', 'tab', 'menuitem',
        'menuitemcheckbox', 'menuitemradio', 'slider', 'spinbutton',
        'treeitem'
    ]);
    const IGNORED_TAGS = new Set([
        'script', 'style', 'noscript', 'meta', 'link', 'head', 'svg', 'path', 'defs', 'symbol', 'template'
    ]);
    const LABELABLE_TAGS = new Set([
        'input', 'select', 'textarea', 'button', 'meter', 'output', 'progress'
    ]);
    const BLOCK_TEXT_TAGS = new Set([
        'div', 'p', 'li', 'tr', 'td', 'th', 'dt', 'dd', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
        'section', 'article', 'header', 'footer', 'nav', 'aside', 'main', 'br', 'hr', 'option',
        'button', 'label'
    ]);

    function getElementClassString(el) {
        if (!el) return '';
        if (typeof el.className === 'string') return el.className;
        if (el.getAttribute) return el.getAttribute('class') || '';
        return '';
    }

    function isAddressContainerMask(el) {
        if (!el) return false;
        const cls = getElementClassString(el);
        if (!/\bmask\b/.test(cls)) return false;
        try {
            if (typeof el.closest === 'function' && el.closest('.address-container')) return true;
        } catch (e) {}
        let p = el.parentElement;
        for (let i = 0; i < 4 && p; i++, p = p.parentElement) {
            if (/\baddress-container\b/.test(getElementClassString(p))) return true;
        }
        return false;
    }

    function isLocalMaskOrTransparentOverlay(el, hit) {
        if (!el || !hit) return false;
        const hitCls = getElementClassString(hit);
        const sameLocalContainer = (el.parentElement && (el.parentElement === hit.parentElement || el.parentElement.contains(hit)))
            || (hit.parentElement && hit.parentElement.contains(el));
        if (hitCls && /\b(mask|overlay|ripple|touch-layer|el-input__suffix|el-select__caret|van-field__right-icon)\b/.test(hitCls)) {
            if (sameLocalContainer) return true;
            try {
                if (typeof el.closest === 'function') {
                    const comp = el.closest('.address-container, .el-select, .van-field, .van-cell, .iw-picker__item, label');
                    if (comp && comp.contains(hit)) return true;
                }
            } catch (e) {}
        }
        if (sameLocalContainer) {
            try {
                const win = (hit.ownerDocument && hit.ownerDocument.defaultView) || window;
                const st = win && typeof win.getComputedStyle === 'function' ? win.getComputedStyle(hit) : null;
                if (st) {
                    const op = parseFloat(st.opacity);
                    const bg = String(st.backgroundColor || '');
                    const isTransparent = op <= 0.25 || bg === 'transparent' || bg === 'rgba(0, 0, 0, 0)';
                    const hitText = cleanText(hit.textContent || '', 20);
                    if (isTransparent && !hitText) {
                        return true;
                    }
                }
            } catch (e) {}
        }
        return false;
    }

    function isElementVisible(el, rect, style) {
        if (!style) return false;
        if (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse') {
            return false;
        }
        if (parseFloat(style.opacity) <= 0.02 && !isAddressContainerMask(el)) {
            return false;
        }
        if (rect.width < 4 || rect.height < 4) {
            return false;
        }
        return true;
    }

    function isInViewport(rect, marginPx) {
        const vv = (typeof window !== 'undefined' && window.visualViewport) ? window.visualViewport : null;
        const vw = (vv && vv.width) ? vv.width : (window.innerWidth || document.documentElement.clientWidth || 360);
        const vh = (vv && vv.height) ? vv.height : (window.innerHeight || document.documentElement.clientHeight || 640);
        const offL = (vv && typeof vv.offsetLeft === 'number') ? vv.offsetLeft : 0;
        const offT = (vv && typeof vv.offsetTop === 'number') ? vv.offsetTop : 0;
        return (
            rect.bottom >= offT - marginPx &&
            rect.top <= offT + vh + marginPx &&
            rect.right >= offL - marginPx &&
            rect.left <= offL + vw + marginPx
        );
    }

    function isTopMostAtCenter(el, rect) {
        const doc = el.ownerDocument || document;
        const win = doc.defaultView || window;
        const vw = win.innerWidth || (doc.documentElement ? doc.documentElement.clientWidth : 0) || 360;
        const vh = win.innerHeight || (doc.documentElement ? doc.documentElement.clientHeight : 0) || 640;
        const cx = Math.min(Math.max(rect.left + rect.width / 2, 1), vw - 1);
        const cy = Math.min(Math.max(rect.top + rect.height / 2, 1), vh - 1);

        if (cx < 0 || cy < 0 || cx > vw || cy > vh) {
            return true; // Off-screen elements skip occlusion point check
        }

        let root = el.getRootNode ? el.getRootNode() : doc;
        if (!root || typeof root.elementFromPoint !== 'function') {
            root = doc;
        }
        const hit = root.elementFromPoint(cx, cy);
        if (!hit) return true;
        if (hit === el || el.contains(hit) || hit.contains(el)) {
            return true;
        }
        // Check label association
        if (hit.tagName && hit.tagName.toLowerCase() === 'label' && hit.control === el) {
            return true;
        }
        if (isLocalMaskOrTransparentOverlay(el, hit)) {
            return true;
        }
        return false;
    }

    function isElementInteractive(el, style, rect, pointerCapturedByAncestor, hiddenSet) {
        const tag = (el.tagName || '').toLowerCase();
        if (!tag || IGNORED_TAGS.has(tag)) return false;

        if (tag === 'input' && (el.type || '').toLowerCase() === 'hidden') {
            return false;
        }
        const cls = getElementClassString(el);
        if (tag === 'label') {
            if (cls && /\b(ui-checkbox|ui-radio|el-checkbox|el-radio|van-checkbox|van-radio|ant-checkbox-wrapper|ant-radio-wrapper)\b/.test(cls)) {
                return true;
            }
            // Skip <label> when its associated form control is already visible in DOM to avoid duplicate refs
            if (el.control) {
                try {
                    const ctrlStyle = window.getComputedStyle(el.control);
                    const ctrlRect = el.control.getBoundingClientRect();
                    if (isElementVisible(el.control, ctrlRect, ctrlStyle)) {
                        return false;
                    }
                    return true;
                } catch (e) {}
            }
        }
        if (cls && /\biw-picker__item\b/.test(cls) && el.querySelector) {
            try {
                const innerContent = el.querySelector('.iw-picker__content');
                if (innerContent) {
                    const iStyle = window.getComputedStyle(innerContent);
                    const iRect = innerContent.getBoundingClientRect();
                    if (isElementVisible(innerContent, iRect, iStyle)) {
                        return false;
                    }
                }
            } catch (e) {}
        }
        if (INTERACTIVE_TAGS.has(tag)) {
            return true;
        }

        const role = (el.getAttribute('role') || '').toLowerCase().trim();
        if (role && INTERACTIVE_ROLES.has(role)) {
            return true;
        }

        if (el.isContentEditable || el.getAttribute('contenteditable') === 'true') {
            return true;
        }

        if (
            el.hasAttribute('onclick') ||
            el.hasAttribute('ng-click') ||
            el.hasAttribute('@click') ||
            el.hasAttribute('v-on:click') ||
            el.hasAttribute('data-action')
        ) {
            return true;
        }

        if (cls && /\b(el-dialog__headerbtn|el-dialog__close|el-message-box__headerbtn|van-popup__close-icon|van-icon-cross|ant-modal-close|modal-close|el-select|el-select__wrapper|el-select-dropdown__item|van-field|van-cell--clickable|iw-picker__content|van-picker-column__item|ant-select-item-option)\b/.test(cls)) {
            return true;
        }
        if (isAddressContainerMask(el)) {
            return true;
        }
        if (el.hasAttribute('data-value') && rect && rect.height > 0 && rect.height <= 280 && rect.width > 0) {
            return true;
        }

        const tabIdx = el.getAttribute('tabindex');
        if (tabIdx !== null && tabIdx !== '-1' && tag !== 'body' && tag !== 'main') {
            return true;
        }

        if (style && style.cursor === 'pointer' && !pointerCapturedByAncestor) {
            // Allow clickable cards, table rows, and list items (avoid huge page wrappers > 280px high)
            if (rect && rect.height > 0 && rect.height <= 280 && rect.width > 0) {
                const textLen = extractVisibleText(el, 360, hiddenSet).length;
                if (textLen > 0 && textLen <= 350) {
                    return true;
                }
            }
        }
        return false;
    }

    function isSensitiveInput(el) {
        const tag = (el.tagName || '').toLowerCase();
        if (tag !== 'input') return false;
        const type = (el.type || '').toLowerCase();
        const auto = (el.getAttribute('autocomplete') || '').toLowerCase();
        const name = (el.name || el.id || '').toLowerCase();
        if (type === 'password') return true;
        if (auto.includes('password') || auto.includes('cc-') || auto.includes('one-time-code')) return true;
        if (name.includes('password') || name.includes('passwd') || name.includes('cvv')) return true;
        return false;
    }

    function cleanText(str, maxLen) {
        if (!str) return '';
        const cleaned = String(str).replace(/\s+/g, ' ').trim();
        if (maxLen && cleaned.length > maxLen) {
            return cleaned.slice(0, maxLen) + '…';
        }
        return cleaned;
    }

    function appendCollapsedText(str, state, cap) {
        if (!str || state.buf.length >= cap) return;
        for (let i = 0; i < str.length; i++) {
            const ch = str[i];
            const code = str.charCodeAt(i);
            const isWs = code <= 32 || code === 160 || (code >= 0x2000 && /\s/.test(ch));
            if (isWs) {
                if (state.buf.length > 0) state.pendingSpace = true;
            } else {
                if (state.pendingSpace && state.buf.length > 0) {
                    state.buf += ' ';
                    if (state.buf.length >= cap) break;
                }
                state.pendingSpace = false;
                state.buf += ch;
                if (state.buf.length >= cap) break;
            }
        }
    }

    /**
     * Zero-reflow visible text extractor: reads textContent/childNodes instead of el.innerText
     * so Chromium Blink never triggers synchronous layout recalculation while scanning.
     */
    function extractVisibleText(root, maxChars, hiddenSet) {
        if (!root) return '';
        const cap = (typeof maxChars === 'number' && maxChars > 0) ? Math.floor(maxChars) : 32768;
        const state = { buf: '', pendingSpace: false };

        if (typeof root.childNodes === 'undefined' &&
            (!root.children || root.children.length === 0) &&
            !root.shadowRoot && !root.__acidShadowRoot) {
            const leafRaw = (typeof root.textContent === 'string' && root.textContent.length > 0)
                ? root.textContent
                : (typeof root.innerText === 'string' ? root.innerText : '');
            appendCollapsedText(leafRaw, state, cap);
            return state.buf;
        }

        const maxSteps = Math.min(120000, Math.max(cap * 8, 4096));
        let steps = 0;
        const stack = [root];
        while (stack.length > 0 && state.buf.length < cap && ++steps <= maxSteps) {
            const cur = stack.pop();
            if (!cur) continue;
            if (cur.__spaceAfter) {
                if (state.buf.length > 0) state.pendingSpace = true;
                continue;
            }
            if (cur.nodeType === 3) {
                appendCollapsedText(cur.nodeValue || '', state, cap);
                continue;
            }
            if (cur.nodeType === 11 || cur.nodeType === 9 || (!cur.nodeType && (cur.childNodes || cur.children))) {
                const fcn = cur.childNodes;
                if (fcn && fcn.length > 0) {
                    for (let i = fcn.length - 1; i >= 0; i--) stack.push(fcn[i]);
                } else if (cur.children && cur.children.length > 0) {
                    for (let i = cur.children.length - 1; i >= 0; i--) stack.push(cur.children[i]);
                }
                continue;
            }
            if (cur.nodeType !== 1) continue;
            if (cur.id === SOM_OVERLAY_ID) continue;

            const tag = (cur.tagName || '').toLowerCase();
            if (IGNORED_TAGS.has(tag)) continue;
            if (cur.hidden === true || (cur.hasAttribute && cur.hasAttribute('hidden'))) continue;
            if (hiddenSet && hiddenSet.has(cur)) continue;
            if (cur.style && (cur.style.display === 'none' || cur.style.visibility === 'hidden')) continue;

            const isBlock = BLOCK_TEXT_TAGS.has(tag);
            if (isBlock && state.buf.length > 0) {
                state.pendingSpace = true;
            }
            if (isBlock && tag !== 'br' && tag !== 'hr') {
                stack.push({ __spaceAfter: true });
            }

            const cn = cur.childNodes;
            if (cn && cn.length > 0) {
                for (let i = cn.length - 1; i >= 0; i--) {
                    stack.push(cn[i]);
                }
            } else if (!cn) {
                if (cur.children && cur.children.length > 0) {
                    for (let i = cur.children.length - 1; i >= 0; i--) {
                        stack.push(cur.children[i]);
                    }
                } else {
                    const mockLeaf = (typeof cur.textContent === 'string' && cur.textContent.length > 0)
                        ? cur.textContent
                        : (typeof cur.innerText === 'string' ? cur.innerText : '');
                    if (mockLeaf) stack.push({ nodeType: 3, nodeValue: mockLeaf });
                }
            }

            const shadow = cur.shadowRoot || cur.__acidShadowRoot;
            if (shadow) {
                stack.push(shadow);
            }
        }
        return state.buf;
    }

    function extractElementLabel(el, labelLookupFn, hiddenSet) {
        let labelText = '';
        const doc = el.ownerDocument || document;
        // 1. Check aria-labelledby
        const labelledBy = el.getAttribute('aria-labelledby');
        if (labelledBy) {
            const parts = labelledBy.trim().split(/\s+/);
            const collected = [];
            for (let p = 0; p < parts.length; p++) {
                const target = (doc && typeof doc.getElementById === 'function')
                    ? doc.getElementById(parts[p])
                    : document.getElementById(parts[p]);
                if (target) {
                    const t = cleanText(extractVisibleText(target, 60, hiddenSet), 50);
                    if (t) collected.push(t);
                }
            }
            if (collected.length > 0) {
                labelText = cleanText(collected.join(' - '), 80);
            }
        }

        // 2. Check native <label>
        if (!labelText && el.labels && el.labels.length > 0) {
            labelText = cleanText(extractVisibleText(el.labels[0], 70, hiddenSet), 60);
        } else if (!labelText && el.id) {
            try {
                let lbl = null;
                if (typeof labelLookupFn === 'function') {
                    lbl = labelLookupFn(doc, el.id);
                } else if (LABELABLE_TAGS.has((el.tagName || '').toLowerCase()) && doc && typeof doc.querySelector === 'function') {
                    lbl = doc.querySelector('label[for="' + el.id.replace(/"/g, '\\"') + '"]');
                }
                if (lbl) labelText = cleanText(extractVisibleText(lbl, 70, hiddenSet), 60);
            } catch (e) {}
        }

        // 3. Check aria-label / title / placeholder / alt
        const aria = el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('placeholder') || el.getAttribute('alt');

        // 4. Check inner text or child SVG title
        const tag = (el.tagName || '').toLowerCase();
        let inner = tag === 'select'
            ? ''
            : cleanText(extractVisibleText(el, 100, hiddenSet), 90);

        if (!inner && !aria && !labelText) {
            const svgTitle = el.querySelector && el.querySelector('svg title, svg[aria-label]');
            if (svgTitle) {
                inner = cleanText(svgTitle.textContent || svgTitle.getAttribute('aria-label'), 60);
            }
        }

        const primary = inner || labelText || aria || el.name || el.id || '';
        if (primary && aria && primary !== aria && !primary.includes(aria)) {
            return cleanText(primary + ' (' + aria + ')', 100);
        }
        return cleanText(primary, 90);
    }

    function hasExplicitTextOrAriaLabel(el, hiddenSet) {
        if (!el) return false;
        if (el.getAttribute) {
            const aria = el.getAttribute('aria-label') || el.getAttribute('aria-labelledby') ||
                el.getAttribute('title') || el.getAttribute('placeholder') || el.getAttribute('alt');
            if (aria && String(aria).trim().length > 0) return true;
        }
        const tag = (el.tagName || '').toLowerCase();
        if (tag !== 'select') {
            const inner = cleanText(extractVisibleText(el, 30, hiddenSet), 30);
            if (inner.length > 0) return true;
        }
        if (el.querySelector) {
            const svgTitle = el.querySelector('svg title, svg[aria-label]');
            if (svgTitle) {
                const st = cleanText(svgTitle.textContent || svgTitle.getAttribute('aria-label'), 30);
                if (st.length > 0) return true;
            }
        }
        return false;
    }

    function extractNearContext(el, hiddenSet) {
        if (!el) return undefined;
        function capNear(raw) {
            if (!raw) return '';
            const cleaned = String(raw).replace(/\s+/g, ' ').trim();
            if (!cleaned) return '';
            return cleaned.length > 24 ? (cleaned.slice(0, 23) + '…') : cleaned;
        }
        try {
            const sibs = [el.previousElementSibling, el.nextElementSibling];
            for (let i = 0; i < sibs.length; i++) {
                const sib = sibs[i];
                if (!sib) continue;
                const txt = capNear(extractVisibleText(sib, 40, hiddenSet));
                if (txt) return txt;
            }
            let cur = el.parentElement;
            for (let depth = 0; depth < 3 && cur; depth++) {
                const pTag = (cur.tagName || '').toLowerCase();
                if (pTag === 'body' || pTag === 'html' || pTag === 'main') break;
                const txt = capNear(extractVisibleText(cur, 60, hiddenSet));
                if (txt) return txt;
                cur = cur.parentElement;
            }
        } catch (e) {}
        return undefined;
    }

    function extractBadge(el, elementLabel, hiddenSet) {
        try {
            if (!el.children || el.children.length === 0 || el.children.length > 12 || !el.querySelector) {
                return undefined;
            }
            const badgeEl = el.querySelector('.badge, .count, .unread, [class*="badge"], [class*="count"], [aria-label*="未读"], [aria-label*="条"]');
            if (badgeEl) {
                const t = cleanText(extractVisibleText(badgeEl, 20, hiddenSet), 15);
                if (t && t.length <= 10 && t !== elementLabel) return t;
            }
        } catch (e) {}
        return undefined;
    }

    // 6. Set-of-Marks (SoM) Overlay Renderer
    function clearSomOverlay() {
        const existing = document.getElementById(SOM_OVERLAY_ID);
        if (existing && existing.parentNode) {
            existing.parentNode.removeChild(existing);
        }
    }

    function renderSomOverlay(items) {
        clearSomOverlay();
        if (!document.body || !items || items.length === 0) return;

        const container = document.createElement('div');
        container.id = SOM_OVERLAY_ID;
        container.setAttribute('data-acid-internal', 'true');
        container.style.cssText = 'position:fixed;top:0;left:0;width:100%;height:100%;pointer-events:none;z-index:2147483647;overflow:hidden;';

        const palette = ['#00FF88', '#00E5FF', '#FFB300', '#FF4081', '#B388FF'];

        for (let i = 0; i < items.length; i++) {
            const item = items[i];
            if (!item.inViewport) continue;
            const b = item.box;
            if (b.width <= 0 || b.height <= 0) continue;

            const color = palette[i % palette.length];
            const box = document.createElement('div');
            box.style.cssText =
                'position:fixed;' +
                'left:' + Math.round(b.x) + 'px;' +
                'top:' + Math.round(b.y) + 'px;' +
                'width:' + Math.round(b.width) + 'px;' +
                'height:' + Math.round(b.height) + 'px;' +
                'border:1.5px solid ' + color + ';' +
                'background:' + color + '14;' +
                'border-radius:3px;' +
                'box-sizing:border-box;' +
                'pointer-events:none;';

            const badge = document.createElement('span');
            badge.textContent = item.ref;
            badge.style.cssText =
                'position:absolute;' +
                'left:-1px;top:-15px;' +
                'background:' + color + ';' +
                'color:#0A0E14;' +
                'font:bold 10px/13px monospace;' +
                'padding:0 3px;' +
                'border-radius:2px;' +
                'white-space:nowrap;' +
                'pointer-events:none;';

            box.appendChild(badge);
            container.appendChild(box);
        }
        document.body.appendChild(container);
    }

    // 7. Main Observation Function
    function observe(options) {
        options = options || {};
        const offset = typeof options.offset === 'number' && options.offset >= 0 ? Math.floor(options.offset) : 0;
        const limit = typeof options.limit === 'number' && options.limit > 0 ? Math.floor(options.limit) :
                      (typeof options.maxElements === 'number' ? Math.floor(options.maxElements) : 180);
        // Default viewportOnly: false for observation snapshots so total candidates and pagination
        // stay 100% deterministic and constant regardless of offset or scroll position.
        const viewportOnly = options.viewportOnly !== undefined
            ? !!options.viewportOnly
            : false;
        const marginPx = typeof options.marginPx === 'number' ? options.marginPx : 240;
        const showSom = options.includeSom !== undefined ? !!options.includeSom : somEnabled;
        const scopeSig = options.selector || options.scope || '';
        const curScope = String(scopeSig);
        const curUrl = (typeof location !== 'undefined' && location.href) ? String(location.href) : '';
        const currentSig = JSON.stringify([viewportOnly, curScope]);

        if (offset === 0 || curUrl !== lastObserveUrl || curScope !== lastObserveScope) {
            refMap = {};
            refMetaMap = {};
        }
        lastObserveSignature = currentSig;
        lastObserveUrl = curUrl;
        lastObserveScope = curScope;
        const items = [];
        let totalCandidates = 0;
        const hiddenSet = typeof WeakSet !== 'undefined' ? new WeakSet() : null;
        const labelLookupCache = [];
        function lookupLabelByFor(doc, forId) {
            if (!doc || !forId) return null;
            let entry = null;
            for (let i = 0; i < labelLookupCache.length; i++) {
                if (labelLookupCache[i].doc === doc) {
                    entry = labelLookupCache[i];
                    break;
                }
            }
            if (!entry) {
                const map = Object.create(null);
                try {
                    if (typeof doc.querySelectorAll === 'function') {
                        const lbls = doc.querySelectorAll('label[for]');
                        if (lbls) {
                            for (let j = 0; j < lbls.length; j++) {
                                const l = lbls[j];
                                const f = l && l.getAttribute ? l.getAttribute('for') : null;
                                if (f && !map[f]) map[f] = l;
                            }
                        }
                    }
                } catch (e) {}
                entry = { doc: doc, map: map };
                labelLookupCache.push(entry);
            }
            return entry.map[forId] || null;
        }
        const maxNodes = (typeof options.maxNodes === 'number' && options.maxNodes > 0) ? Math.floor(options.maxNodes) : 8000;
        const maxMs = (typeof options.maxMs === 'number' && options.maxMs > 0) ? options.maxMs : 220;
        const scanStartMs = Date.now();
        let visitedNodes = 0;
        let budgetTruncated = false;

        function isRedundantChildOf(el, label, rect, parent) {
            if (!parent || !label) return false;
            const tag = (el.tagName || '').toLowerCase();
            const role = (el.getAttribute('role') || '').toLowerCase().trim();

            // Distinct action widgets are never redundant text children
            if (tag === 'input' || tag === 'select' || tag === 'textarea' || tag === 'button') return false;
            if (tag === 'a' && el.hasAttribute('href')) return false;
            if (role && (role === 'button' || role === 'link' || role === 'checkbox' ||
                         role === 'radio' || role === 'switch' || role === 'tab' ||
                         role === 'menuitem' || role === 'option')) {
                return false;
            }
            if (el.hasAttribute('onclick') || el.hasAttribute('ng-click') ||
                el.hasAttribute('@click') || el.hasAttribute('v-on:click') ||
                el.hasAttribute('data-action')) {
                return false;
            }

            // Check if child text is contained inside parent container's text and child rect is within parent rect
            const pb = parent.box;
            if (parent.label && (parent.label === label || parent.label.includes(label))) {
                if (rect.left >= pb.x - 4 && rect.top >= pb.y - 4 &&
                    rect.right <= pb.x + pb.width + 4 && rect.bottom <= pb.y + pb.height + 4) {
                    return true;
                }
            }
            return false;
        }

        // Geometric sibling duplicate collision check (e.g. Gmail sidebar span right over a)
        const recentPlaced = [];
        function isGeometricSiblingDuplicate(el, rect) {
            const tag = (el.tagName || '').toLowerCase();
            const role = (el.getAttribute('role') || '').toLowerCase().trim();
            for (let k = recentPlaced.length - 1; k >= 0; k--) {
                const prev = recentPlaced[k];
                const pb = prev.box;
                const samePos = Math.abs(rect.left - pb.x) <= 4 &&
                                Math.abs(rect.top - pb.y) <= 4 &&
                                Math.abs(rect.width - pb.width) <= 6 &&
                                Math.abs(rect.height - pb.height) <= 6;
                if (samePos) {
                    const isCurAction = tag === 'a' || tag === 'button' || tag === 'input' || role === 'button' || role === 'link';
                    const isPrevAction = prev.tag === 'a' || prev.tag === 'button' || prev.tag === 'input' || prev.role === 'button' || prev.role === 'link';
                    if (isPrevAction && !isCurAction) {
                        return true;
                    }
                }
            }
            return false;
        }

        const visitedElements = new Set();

        function walk(node, activeParent, frameOffsetX, frameOffsetY, pointerCapturedByAncestor) {
            if (!node || budgetTruncated) return;
            if (node.nodeType !== Node.ELEMENT_NODE) return;
            if (node.id === SOM_OVERLAY_ID) return;
            if (visitedElements.has(node)) return;
            visitedElements.add(node);

            visitedNodes++;
            if (visitedNodes > maxNodes || ((visitedNodes & 63) === 0 && (Date.now() - scanStartMs) > maxMs)) {
                budgetTruncated = true;
                return;
            }

            const el = node;
            const tag = (el.tagName || '').toLowerCase();
            if (!tag || IGNORED_TAGS.has(tag) || el.hidden === true || (el.hasAttribute && el.hasAttribute('hidden'))) {
                if (hiddenSet) hiddenSet.add(el);
                return;
            }

            const fx = frameOffsetX || 0;
            const fy = frameOffsetY || 0;
            const ownerWin = (el.ownerDocument && el.ownerDocument.defaultView) ? el.ownerDocument.defaultView : window;
            const style = (ownerWin && typeof ownerWin.getComputedStyle === 'function' ? ownerWin : window).getComputedStyle(el);
            if (!style || style.display === 'none' || style.contentVisibility === 'hidden') {
                if (hiddenSet) hiddenSet.add(el);
                return;
            }
            let nextPointerCaptured = !!(pointerCapturedByAncestor && style.cursor === 'pointer');

            const localRect = el.getBoundingClientRect();
            const rect = {
                left: localRect.left + fx,
                top: localRect.top + fy,
                right: localRect.right + fx,
                bottom: localRect.bottom + fy,
                width: localRect.width,
                height: localRect.height
            };
            let nextParent = activeParent;

            if (isElementVisible(el, rect, style)) {
                const inVp = isInViewport(rect, 0);
                const inExtendedVp = isInViewport(rect, marginPx);

                if ((!viewportOnly || inExtendedVp) && isElementInteractive(el, style, localRect, pointerCapturedByAncestor, hiddenSet)) {
                    if (!inVp || isTopMostAtCenter(el, localRect)) {
                        const role = (el.getAttribute('role') || '').toLowerCase().trim() || tag;
                        const elCls = getElementClassString(el);
                        const isSpecialWidget = isAddressContainerMask(el)
                            || (elCls && /\b(iw-picker__content|van-picker-column__item|el-select|el-select__wrapper|el-select-dropdown__item|van-field|van-cell--clickable|ui-checkbox|ui-radio|ant-select-item-option)\b/.test(elCls))
                            || (el.hasAttribute && el.hasAttribute('data-value'))
                            || role === 'option';
                        let label = extractElementLabel(el, lookupLabelByFor, hiddenSet);
                        const hasExplicitLabel = hasExplicitTextOrAriaLabel(el, hiddenSet);
                        const nearCtx = !hasExplicitLabel ? extractNearContext(el, hiddenSet) : undefined;
                        if (!label && isAddressContainerMask(el)) {
                            label = nearCtx || 'address-mask';
                        }
                        const hasIconChild = !!(el.querySelector && el.querySelector('svg, img, i, [class*="icon"]'));

                        const isRedundant = !isSpecialWidget && (
                            isRedundantChildOf(el, label, rect, activeParent) ||
                            isGeometricSiblingDuplicate(el, rect)
                        );

                        if (!isRedundant && (label || nearCtx || tag !== 'div' && tag !== 'span' || role !== tag || hasIconChild || isSpecialWidget)) {
                            totalCandidates++;
                            if (style.cursor === 'pointer') {
                                nextPointerCaptured = true;
                            }

                            const currentCandidate = {
                                tag: tag,
                                role: role,
                                label: label,
                                box: {
                                    x: Math.round(rect.left),
                                    y: Math.round(rect.top),
                                    width: Math.round(rect.width),
                                    height: Math.round(rect.height)
                                }
                            };
                            recentPlaced.push(currentCandidate);
                            if (recentPlaced.length > 8) recentPlaced.shift();
                            nextParent = currentCandidate;

                            // Preserve/backfill prior page refs when offset > 0 without overwriting live entries,
                            // and record items within the requested [offset, offset + limit) slice.
                            const curRefName = 'e' + totalCandidates;
                            if (totalCandidates <= offset) {
                                if (!refMap[curRefName] || !refMap[curRefName].isConnected) {
                                    refMap[curRefName] = el;
                                    refMetaMap[curRefName] = {
                                        tag: tag,
                                        role: role,
                                        label: label,
                                        id: el.id || '',
                                        className: (el.className || '').toString().trim(),
                                        name: el.getAttribute('name') || '',
                                        href: el.getAttribute('href') || ''
                                    };
                                }
                            }
                            if (totalCandidates > offset && items.length < limit) {
                                const ref = curRefName;
                                refMap[ref] = el;
                                refMetaMap[ref] = {
                                    tag: tag,
                                    role: role,
                                    label: label,
                                    id: el.id || '',
                                    className: (el.className || '').toString().trim(),
                                    name: el.getAttribute('name') || '',
                                    href: el.getAttribute('href') || ''
                                };
                                const inputType = tag === 'input' ? (el.type || 'text').toLowerCase() : undefined;
                                let associatedFileInput = null;
                                if (tag === 'label') {
                                    let ctrl = el.control || null;
                                    if (!ctrl && el.getAttribute) {
                                        const forId = el.getAttribute('for');
                                        if (forId) {
                                            const rootNode = el.getRootNode ? el.getRootNode() : (el.ownerDocument || document);
                                            if (rootNode && typeof rootNode.getElementById === 'function') {
                                                ctrl = rootNode.getElementById(forId);
                                            } else if (document && typeof document.getElementById === 'function') {
                                                ctrl = document.getElementById(forId);
                                            }
                                        }
                                    }
                                    if (ctrl && ctrl.tagName && ctrl.tagName.toLowerCase() === 'input' &&
                                        (ctrl.type || '').toLowerCase() === 'file') {
                                        associatedFileInput = ctrl;
                                    }
                                }
                                const fileInputEl = (tag === 'input' && inputType === 'file') ? el : associatedFileInput;
                                const fileTrigger = associatedFileInput ? true : undefined;
                                const acceptTypes = fileInputEl ? (cleanText(fileInputEl.getAttribute('accept') || '', 60) || undefined) : undefined;
                                const fileMultiple = (fileInputEl && fileInputEl.multiple) ? true : undefined;
                                const disabled = !!el.disabled || el.getAttribute('aria-disabled') === 'true';
                                const readonly = !!el.readOnly || el.getAttribute('aria-readonly') === 'true';
                                const checked = (tag === 'input' && (inputType === 'checkbox' || inputType === 'radio')) ? !!el.checked : undefined;
                                const ariaExp = el.getAttribute('aria-expanded');
                                const ariaSel = el.getAttribute('aria-selected');
                                const expanded = ariaExp !== null ? ariaExp === 'true' : undefined;
                                const selected = ariaSel !== null ? ariaSel === 'true' : undefined;
                                const badge = extractBadge(el, label, hiddenSet);

                                let val = undefined;
                                if (tag === 'input' || tag === 'textarea' || tag === 'select') {
                                    val = isSensitiveInput(el) ? '***' : cleanText(el.value, 60);
                                } else if (el.isContentEditable || el.getAttribute('contenteditable') === 'true') {
                                    val = cleanText(extractVisibleText(el, 80, hiddenSet), 60);
                                } else if (el.hasAttribute('aria-valuenow')) {
                                    val = el.getAttribute('aria-valuenow');
                                }

                                let href = undefined;
                                if (tag === 'a' && el.href) {
                                    let rawHref = el.getAttribute('href') || el.href;
                                    if (rawHref && rawHref !== '#' && !rawHref.startsWith('javascript:')) {
                                        if (rawHref.includes('?') && rawHref.length > 45) {
                                            try {
                                                const u = new URL(rawHref, location.href);
                                                const q = u.searchParams.get('q') || u.searchParams.get('query') || u.searchParams.get('wd');
                                                rawHref = q ? (u.pathname + '?q=' + encodeURIComponent(q)) : u.pathname;
                                            } catch (e) {
                                                rawHref = rawHref.split('?')[0];
                                            }
                                        }
                                        href = cleanText(rawHref, 75);
                                    }
                                }

                                let optionsList = undefined;
                                if (tag === 'select' && el.options) {
                                    optionsList = [];
                                    for (let k = 0; k < Math.min(el.options.length, 15); k++) {
                                        const opt = el.options[k];
                                        optionsList.push(cleanText(opt.value + ':' + opt.text, 40));
                                    }
                                }

                                const meta = {
                                    ref: ref,
                                    tag: tag,
                                    role: role,
                                    type: inputType,
                                    fileTrigger: fileTrigger,
                                    accept: acceptTypes,
                                    fileMultiple: fileMultiple,
                                    label: label,
                                    near: nearCtx,
                                    value: val,
                                    badge: badge,
                                    href: href,
                                    options: optionsList,
                                    disabled: disabled,
                                    readonly: readonly ? true : undefined,
                                    checked: checked,
                                    expanded: expanded,
                                    selected: selected,
                                    inViewport: inVp,
                                    box: {
                                        x: Math.round(rect.left),
                                        y: Math.round(rect.top),
                                        width: Math.round(rect.width),
                                        height: Math.round(rect.height)
                                    }
                                };
                                refMetaMap[ref].inViewport = inVp;
                                refMetaMap[ref].box = meta.box;
                                items.push(meta);
                            }
                        }
                    }
                }
            }

            // Traverse Shadow DOM if present
            const shadow = el.shadowRoot || el.__acidShadowRoot;
            if (shadow && shadow.children) {
                for (let s = 0; s < shadow.children.length; s++) {
                    if (budgetTruncated) break;
                    walk(shadow.children[s], nextParent, fx, fy, nextPointerCaptured);
                }
            }

            // Traverse same-origin iframe if accessible
            if (tag === 'iframe' && !budgetTruncated) {
                try {
                    const doc = el.contentDocument;
                    if (doc && doc.body) {
                        const cl = typeof el.clientLeft === 'number' ? el.clientLeft : 0;
                        const ct = typeof el.clientTop === 'number' ? el.clientTop : 0;
                        walk(doc.body, nextParent, rect.left + cl, rect.top + ct, false);
                    }
                } catch (e) {}
            }

            const children = el.children;
            if (children) {
                for (let i = 0; i < children.length; i++) {
                    if (budgetTruncated) break;
                    walk(children[i], nextParent, fx, fy, nextPointerCaptured);
                }
            }
        }

        let rootNode = document.body;
        let scopedSelector = null;
        if (options.selector || options.scope) {
            try {
                const sel = (options.selector || options.scope).trim();
                const matched = document.querySelector(sel);
                if (matched) {
                    rootNode = matched;
                    scopedSelector = sel;
                }
            } catch (e) {}
        }

        if (rootNode) {
            if (!scopedSelector && rootNode === document.body && typeof document.querySelectorAll === 'function') {
                try {
                    const modalCandidates = document.querySelectorAll(
                        '[role="dialog"], [role="alertdialog"], [aria-modal="true"], dialog[open], ' +
                        '.el-dialog, .el-message-box, .van-dialog, .van-popup, .ant-modal, .modal.show'
                    );
                    const visibleModals = [];
                    for (let mIdx = 0; mIdx < modalCandidates.length; mIdx++) {
                        const m = modalCandidates[mIdx];
                        if (!m || m.id === SOM_OVERLAY_ID) continue;
                        try {
                            const mStyle = window.getComputedStyle ? window.getComputedStyle(m) : (m.style || {});
                            const mRect = m.getBoundingClientRect ? m.getBoundingClientRect() : { left: 0, top: 0, right: 100, bottom: 100, width: 100, height: 100 };
                            if (isElementVisible(m, mRect, mStyle) && mRect.width >= 20 && mRect.height >= 20 && isInViewport(mRect, 40)) {
                                const z = parseInt(mStyle.zIndex, 10);
                                visibleModals.push({ el: m, z: Number.isFinite(z) ? z : 0 });
                            }
                        } catch (ignoreModal) {}
                    }
                    visibleModals.sort((a, b) => b.z - a.z);
                    for (let mIdx = 0; mIdx < visibleModals.length; mIdx++) {
                        if (budgetTruncated) break;
                        walk(visibleModals[mIdx].el, null, 0, 0, false);
                    }
                } catch (ignoreModalQuery) {}
            }
            walk(rootNode, null, 0, 0, false);
        }

        // Expose self-healing window.__refs for direct access via eval
        try {
            window.__refs = new Proxy(refMap, {
                get: function(target, prop) {
                    if (typeof prop !== 'string') return target[prop];
                    const el = target[prop];
                    if (el && el.isConnected) return el;
                    const res = resolveTargetElement({ ref: prop });
                    return res.ok ? res.el : undefined;
                }
            });
            window.__refMeta = refMetaMap;
        } catch (e) {}

        // Clear overlay before extracting body text so SoM badge numbers are not included in page excerpt
        clearSomOverlay();
        const textOffset = typeof options.textOffset === 'number' && options.textOffset >= 0 ? Math.floor(options.textOffset) : 0;
        const textLimit = typeof options.textLimit === 'number' && options.textLimit > 0 ? Math.floor(options.textLimit) : 1200;
        const textCap = Math.max(textOffset + textLimit + 4096, 32768);
        const effectiveTextCap = budgetTruncated ? Math.min(textCap, textOffset + textLimit + 2048) : textCap;
        const normalizedBodyText = document.body ? extractVisibleText(document.body, effectiveTextCap, hiddenSet) : '';
        const totalTextChars = normalizedBodyText.length;
        const slicedText = normalizedBodyText.slice(textOffset, textOffset + textLimit);

        if (showSom) {
            renderSomOverlay(items);
        }

        // Build LLM-friendly compact outline (Playwright MCP + browser-use hybrid format)
        const scrollY = Math.round(window.scrollY || document.documentElement.scrollTop || 0);
        const vh = Math.round(window.innerHeight || document.documentElement.clientHeight || 0);
        const vw = Math.round(window.innerWidth || document.documentElement.clientWidth || 0);
        const scrollHeight = Math.round(Math.max(
            document.body ? document.body.scrollHeight : 0,
            document.documentElement ? document.documentElement.scrollHeight : 0,
            vh
        ));
        const maxScroll = Math.max(scrollHeight - vh, 1);
        const scrollPct = Math.min(100, Math.round((scrollY / maxScroll) * 100));

        const lines = [];
        lines.push('Page: ' + cleanText(document.title, 100));
        lines.push('URL: ' + location.href);
        if (scopedSelector) {
            lines.push('Scope: ' + scopedSelector);
        }
        lines.push('Mode: ' + (desktopSpoofEnabled ? 'Desktop(1280px)' : 'Mobile') +
            ' | Viewport: ' + vw + 'x' + vh +
            ' | Scroll: ' + scrollY + '/' + scrollHeight + ' (' + scrollPct + '%)' +
            ' | Rev: ' + documentRevision);

        const endIdx = offset + items.length;
        let elementsHeader = 'Interactive Elements (' + items.length;
        if (items.length === 0) {
            if (offset > 0 || totalCandidates > 0) {
                elementsHeader += ' | offset=' + offset + ', total=' + totalCandidates;
            }
        } else if (totalCandidates > items.length || offset > 0) {
            elementsHeader += ' | showing ' + (offset + 1) + '-' + endIdx + ' of ' + totalCandidates;
        }
        elementsHeader += '):';
        lines.push(elementsHeader);

        for (let i = 0; i < items.length; i++) {
            const it = items[i];
            let desc = '[' + it.ref + '] ' + it.tag;
            if (it.type) desc += '(' + it.type + ')';
            else if (it.fileTrigger) desc += '(file-trigger)';
            else if (it.role && it.role !== it.tag) desc += '(' + it.role + ')';
            if (it.label) desc += ' "' + it.label + '"';
            if (it.near) desc += ' near="' + it.near + '"';
            if (it.badge) desc += ' badge="' + it.badge + '"';
            if (it.accept) desc += ' accept="' + it.accept + '"';
            if (it.fileMultiple) desc += ' [multiple]';
            if (it.value !== undefined && it.value !== '') desc += ' value="' + it.value + '"';
            if (it.checked !== undefined) desc += ' checked=' + it.checked;
            if (it.expanded !== undefined) desc += ' expanded=' + it.expanded;
            if (it.selected !== undefined) desc += ' selected=' + it.selected;
            if (it.disabled) desc += ' [disabled]';
            if (it.readonly) desc += ' [readonly]';
            if (it.href) desc += ' -> ' + it.href;
            if (it.options && it.options.length > 0) desc += ' options=[' + it.options.join(', ') + ']';
            if (!it.inViewport) desc += ' [offscreen]';
            if (options.includeCoords || showSom) {
                desc += ' @(' + it.box.x + ',' + it.box.y + ',' + it.box.width + 'x' + it.box.height + ')';
            }
            lines.push('  ' + desc);
        }

        if (offset > 0 && totalCandidates <= offset) {
            const isMobile = !desktopSpoofEnabled && vw < 600;
            let outNotice = 'Notice: [OFFSET_OUT_OF_BOUNDS] offset=' + offset + ' exceeds total elements (' + totalCandidates + '). ';
            if (isMobile) {
                outNotice += 'Current page is in Mobile mode (' + vw + 'x' + vh + ') with only ' + totalCandidates + ' elements. If you need the full PC layout/table, use browser(action="set_mode", mode="desktop") first.';
            } else {
                outNotice += 'End of element stream reached (total=' + totalCandidates + '). Use observe(offset=' + Math.max(0, totalCandidates - limit) + ') to see the final slice.';
            }
            lines.push(outNotice);
        } else if (totalCandidates > endIdx) {
            const remaining = totalCandidates - endIdx;
            lines.push('Notice: [COLLAPSED_ELEMENTS] ' + remaining + ' elements omitted (offset=' + offset + ', limit=' + limit + ', total=' + totalCandidates + '). Use observe(offset=' + endIdx + ') to view next slice, or observe(selector="...") to inspect a specific sub-tree.');
        }
        if (budgetTruncated) {
            lines.push('Notice: [SCAN_BUDGET_REACHED] DOM scan capped (' + visitedNodes + ' nodes) to keep page responsive. Use observe(selector="...") to inspect a specific container.');
        }

        if (slicedText) {
            let textHeader = 'Page Text Excerpt';
            if (totalTextChars > textLimit || textOffset > 0) {
                textHeader += ' (chars ' + textOffset + '-' + Math.min(totalTextChars, textOffset + slicedText.length) + ' of ' + totalTextChars + ')';
            }
            textHeader += ':';
            lines.push(textHeader);
            lines.push('  ' + slicedText);

            if (textOffset + slicedText.length < totalTextChars) {
                const remChars = totalTextChars - (textOffset + slicedText.length);
                lines.push('  [... ' + remChars + ' chars remaining. Use observe(text_offset=' + (textOffset + slicedText.length) + ') to read more]');
            }
        }

        const vv = (typeof window !== 'undefined' && window.visualViewport) ? window.visualViewport : null;
        const vvWidth = (vv && vv.width) ? vv.width : vw;
        const vvHeight = (vv && vv.height) ? vv.height : vh;
        const vvOffsetLeft = (vv && typeof vv.offsetLeft === 'number') ? vv.offsetLeft : 0;
        const vvOffsetTop = (vv && typeof vv.offsetTop === 'number') ? vv.offsetTop : 0;
        const vvScale = (vv && typeof vv.scale === 'number') ? vv.scale : 1;

        return {
            ok: true,
            url: location.href,
            title: document.title || '',
            scope: scopedSelector,
            mode: desktopSpoofEnabled ? 'desktop' : 'mobile',
            revision: documentRevision,
            msSinceLastMutation: Date.now() - lastMutationTime,
            viewport: {
                width: vw,
                height: vh,
                vvWidth: vvWidth,
                vvHeight: vvHeight,
                vvOffsetLeft: vvOffsetLeft,
                vvOffsetTop: vvOffsetTop,
                vvScale: vvScale,
                dpr: window.devicePixelRatio || 1,
                scrollY: scrollY,
                scrollHeight: scrollHeight,
                scrollPercent: scrollPct
            },
            elementCount: items.length,
            elements: items,
            collapsed: {
                total: totalCandidates,
                offset: offset,
                limit: limit,
                shown: items.length,
                remaining: Math.max(0, totalCandidates - endIdx),
                hasMore: totalCandidates > endIdx
            },
            budgetTruncated: budgetTruncated,
            textExcerpt: {
                totalChars: totalTextChars,
                offset: textOffset,
                limit: textLimit,
                hasMore: textOffset + slicedText.length < totalTextChars
            },
            compactText: lines.join('\n')
        };
    }

    // 8. Fingerprint & Semantic Target Resolver (Auto-Healing & Semantic Locators)
    function collectAllSearchRoots() {
        const roots = [];
        const visitedDocs = [];
        const visitedRoots = [];
        function scanRoot(root) {
            if (!root || visitedRoots.indexOf(root) >= 0) return;
            visitedRoots.push(root);
            roots.push(root);
            try {
                const startEl = root.body || root.documentElement || root;
                const stack = [startEl];
                while (stack.length > 0) {
                    const node = stack.pop();
                    if (!node) continue;
                    const shadow = node.shadowRoot || node.__acidShadowRoot;
                    if (shadow && visitedRoots.indexOf(shadow) < 0) {
                        scanRoot(shadow);
                    }
                    const tag = (node.tagName || '').toLowerCase();
                    if (tag === 'iframe') {
                        try {
                            const doc = node.contentDocument;
                            if (doc && visitedDocs.indexOf(doc) < 0) {
                                visitedDocs.push(doc);
                                scanRoot(doc);
                            }
                        } catch (ignored) {}
                    }
                    const ch = node.children;
                    if (ch) {
                        for (let i = ch.length - 1; i >= 0; i--) {
                            stack.push(ch[i]);
                        }
                    }
                }
            } catch (ignored) {}
        }
        visitedDocs.push(document);
        scanRoot(document);
        return roots;
    }

    function querySelectorAllDeep(selector) {
        const results = [];
        const roots = collectAllSearchRoots();
        for (let r = 0; r < roots.length; r++) {
            const root = roots[r];
            if (!root || typeof root.querySelectorAll !== 'function') continue;
            try {
                const matched = root.querySelectorAll(selector);
                if (matched) {
                    for (let i = 0; i < matched.length; i++) {
                        results.push(matched[i]);
                    }
                }
            } catch (ignored) {}
        }
        return results;
    }

    function querySelectorDeep(selector) {
        const roots = collectAllSearchRoots();
        for (let r = 0; r < roots.length; r++) {
            const root = roots[r];
            if (!root || typeof root.querySelector !== 'function') continue;
            try {
                const found = root.querySelector(selector);
                if (found) return found;
            } catch (ignored) {}
        }
        return null;
    }

    function findElementByIdDeep(id) {
        if (!id) return null;
        const roots = collectAllSearchRoots();
        for (let r = 0; r < roots.length; r++) {
            const root = roots[r];
            try {
                if (typeof root.getElementById === 'function') {
                    const byId = root.getElementById(id);
                    if (byId && byId.isConnected) return byId;
                } else if (typeof root.querySelector === 'function') {
                    const bySel = root.querySelector('[id=' + JSON.stringify(id) + ']');
                    if (bySel && bySel.isConnected) return bySel;
                }
            } catch (ignored) {}
        }
        return null;
    }

    function containsDeepText(needle) {
        const normNeedle = cleanText(needle);
        if (!normNeedle) return false;
        const roots = collectAllSearchRoots();
        for (let r = 0; r < roots.length; r++) {
            const root = roots[r];
            // extractVisibleText already traverses shadowRoot/__acidShadowRoot in one O(N) pass;
            // only start from document roots so Shadow DOMs are never re-walked quadratically.
            if (!root || (!root.body && !root.documentElement)) continue;
            const target = root.body || root.documentElement;
            const txt = extractVisibleText(target, 150000, null);
            if (txt && txt.includes(normNeedle)) return true;
        }
        return false;
    }

    function getDeepActiveElement() {
        let ae = document.activeElement;
        while (ae) {
            if (ae.contentDocument && ae.contentDocument.activeElement) {
                ae = ae.contentDocument.activeElement;
            } else if ((ae.shadowRoot || ae.__acidShadowRoot) && (ae.shadowRoot || ae.__acidShadowRoot).activeElement) {
                ae = (ae.shadowRoot || ae.__acidShadowRoot).activeElement;
            } else {
                break;
            }
        }
        return ae || null;
    }

    function findElementByFingerprint(meta) {
        if (!meta) return null;
        if (meta.id) {
            try {
                const byId = findElementByIdDeep(meta.id);
                if (byId && byId.isConnected) return byId;
            } catch (e) {}
        }
        const validTag = meta.tag && /^[a-z0-9-]+$/i.test(meta.tag) ? meta.tag : '';
        if (meta.href) {
            try {
                const sel = (validTag || '') + '[href=' + JSON.stringify(meta.href) + ']';
                const candidates = querySelectorAllDeep(sel);
                for (let i = 0; i < candidates.length; i++) {
                    const byHref = candidates[i];
                    if (!byHref || !byHref.isConnected) continue;
                    if (!meta.label || extractElementLabel(byHref) === meta.label) return byHref;
                }
                if (candidates.length === 1 && candidates[0].isConnected) return candidates[0];
            } catch (e) {}
        }
        if (meta.name) {
            try {
                const sel = (validTag || '') + '[name=' + JSON.stringify(meta.name) + ']';
                const candidates = querySelectorAllDeep(sel);
                for (let i = 0; i < candidates.length; i++) {
                    const byName = candidates[i];
                    if (!byName || !byName.isConnected) continue;
                    if (!meta.label || extractElementLabel(byName) === meta.label) return byName;
                }
                if (candidates.length === 1 && candidates[0].isConnected) return candidates[0];
            } catch (e) {}
        }
        if (meta.label && meta.label.length >= 2) {
            const candidates = querySelectorAllDeep(validTag || 'button, a, div, span, input');
            const want = cleanText(meta.label, 80);
            for (let i = 0; i < candidates.length; i++) {
                const c = candidates[i];
                if (!c.isConnected) continue;
                const cLabel = extractElementLabel(c).trim();
                if (cLabel === meta.label || (want && cleanText(cLabel, 80) === want)) {
                    return c;
                }
            }
        }
        return null;
    }

    function findElementByText(query, exact) {
        if (!query) return null;
        const text = String(query).trim();
        if (!text) return null;

        const interactives = querySelectorAllDeep(
            'button, a, input, select, textarea, label, [role="button"], [role="link"], [role="tab"], [role="menuitem"], [role="option"], [role="radio"], [role="checkbox"], [role="combobox"], .iw-picker__content, .van-picker-column__item, .el-select, .el-select-dropdown__item, .van-field, .van-cell--clickable, [data-value], [onclick], [tabindex]'
        );
        let partialMatch = null;
        for (let i = 0; i < interactives.length; i++) {
            const el = interactives[i];
            if (!el.isConnected) continue;
            const elWin = (el.ownerDocument && el.ownerDocument.defaultView && typeof el.ownerDocument.defaultView.getComputedStyle === 'function')
                ? el.ownerDocument.defaultView : window;
            const style = elWin.getComputedStyle(el);
            if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') continue;
            const label = extractElementLabel(el).trim();
            if (label === text) {
                return el;
            }
            if (!exact && label && label.includes(text) && !partialMatch) {
                partialMatch = el;
            }
        }
        if (partialMatch) return partialMatch;

        const textNodes = querySelectorAllDeep('div, span, p, li, h1, h2, h3, h4, h5, h6, label');
        for (let i = 0; i < textNodes.length; i++) {
            const el = textNodes[i];
            if (!el.isConnected) continue;
            const elWin = (el.ownerDocument && el.ownerDocument.defaultView && typeof el.ownerDocument.defaultView.getComputedStyle === 'function')
                ? el.ownerDocument.defaultView : window;
            const style = elWin.getComputedStyle(el);
            if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') continue;
            const label = extractVisibleText(el, text.length + 60, null);
            if (label === text) {
                return el;
            }
            if (!exact && label && label.includes(text) && !partialMatch && label.length < text.length + 30) {
                partialMatch = el;
            }
        }
        return partialMatch;
    }

    function resolveTargetElement(opts) {
        if (!opts) return { ok: false, error: 'NO_TARGET_SPECIFIED', message: 'No target ref, text, or selector specified.' };
        if (typeof opts === 'string') {
            opts = { ref: opts };
        }

        const ref = (opts.ref || '').trim();
        const text = (opts.text || '').trim();
        const selector = (opts.selector || '').trim();
        let reResolved = false;
        let matchedBy = 'ref';
        let matchedEl = null;

        // 1. Ref match with auto-healing
        if (ref) {
            const el = refMap[ref];
            if (el && el.isConnected) {
                matchedEl = el;
            } else {
                const meta = refMetaMap[ref];
                if (meta) {
                    matchedEl = findElementByFingerprint(meta);
                    if (matchedEl) {
                        reResolved = true;
                        refMap[ref] = matchedEl;
                    }
                }
            }
        }

        // 2. Selector fallback
        if (!matchedEl && selector) {
            try {
                const el = querySelectorDeep(selector);
                if (el && el.isConnected) {
                    matchedEl = el;
                    matchedBy = 'selector';
                }
            } catch (ignored) {}
        }

        // 3. Text semantic fallback
        if (!matchedEl && text) {
            matchedEl = findElementByText(text, opts.exact);
            if (matchedEl) {
                matchedBy = 'text';
            }
        }

        if (!matchedEl) {
            if (ref && refMap[ref] && !refMap[ref].isConnected) {
                return {
                    ok: false,
                    error: 'STALE_ELEMENT_REF',
                    message: 'Element ' + ref + ' detached from DOM and fingerprint auto-healing could not relocate it.',
                    ref: ref
                };
            }
            return {
                ok: false,
                error: 'ELEMENT_NOT_FOUND',
                message: 'Could not resolve element with ' + (ref ? 'ref="' + ref + '" ' : '') + (text ? 'text="' + text + '" ' : '') + (selector ? 'selector="' + selector + '"' : '')
            };
        }

        return {
            ok: true,
            el: matchedEl,
            ref: ref || undefined,
            matchedBy: matchedBy,
            re_resolved: reResolved
        };
    }

    function getElementViewportRect(el) {
        let rect = el.getBoundingClientRect();
        let left = rect.left;
        let top = rect.top;
        let curWin = el.ownerDocument ? el.ownerDocument.defaultView : window;
        while (curWin && curWin !== window) {
            let frameEl = null;
            try {
                frameEl = curWin.frameElement;
            } catch (e) {
                break;
            }
            if (!frameEl) break;
            const fRect = frameEl.getBoundingClientRect();
            const cl = typeof frameEl.clientLeft === 'number' ? frameEl.clientLeft : 0;
            const ct = typeof frameEl.clientTop === 'number' ? frameEl.clientTop : 0;
            left += fRect.left + cl;
            top += fRect.top + ct;
            curWin = frameEl.ownerDocument ? frameEl.ownerDocument.defaultView : null;
        }
        return {
            left: left,
            top: top,
            right: left + rect.width,
            bottom: top + rect.height,
            width: rect.width,
            height: rect.height
        };
    }

    // 9. Prepare Element for Native Touch / Click
    function prepareClick(targetOpts) {
        const resolved = resolveTargetElement(targetOpts);
        if (!resolved.ok) {
            return resolved;
        }
        const el = resolved.el;
        const ref = resolved.ref || 'target';

        const vvInit = (typeof window !== 'undefined' && window.visualViewport) ? window.visualViewport : null;
        const vwInit = (vvInit && vvInit.width) ? vvInit.width : (window.innerWidth || document.documentElement.clientWidth || 360);
        const vhInit = (vvInit && vvInit.height) ? vvInit.height : (window.innerHeight || document.documentElement.clientHeight || 640);
        const offLInit = (vvInit && typeof vvInit.offsetLeft === 'number') ? vvInit.offsetLeft : 0;
        const offTInit = (vvInit && typeof vvInit.offsetTop === 'number') ? vvInit.offsetTop : 0;
        let rect = getElementViewportRect(el);
        if (rect.top < offTInit + vhInit * 0.05 || rect.bottom > offTInit + vhInit * 0.95
            || rect.left < offLInit + 2 || rect.right > offLInit + vwInit - 2) {
            try {
                el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
            } catch (e) {
                el.scrollIntoView(true);
            }
            rect = getElementViewportRect(el);
        }

        const localRect = el.getBoundingClientRect();
        const cssX = rect.left + rect.width / 2;
        const cssY = rect.top + rect.height / 2;
        const vv = window.visualViewport;
        const scale = vv ? vv.scale : 1;
        const vvWidth = (vv && vv.width) ? vv.width : (window.innerWidth || document.documentElement.clientWidth || 0);
        const vvHeight = (vv && vv.height) ? vv.height : (window.innerHeight || document.documentElement.clientHeight || 0);
        const offsetLeft = vv ? vv.offsetLeft : 0;
        const offsetTop = vv ? vv.offsetTop : 0;
        const outOfHorizontalBounds = vvWidth > 0 && (rect.right > offsetLeft + vvWidth || rect.left < offsetLeft);
        const label = extractElementLabel(el);

        const doc = el.ownerDocument || document;
        const hitEl = doc.elementFromPoint(localRect.left + localRect.width / 2, localRect.top + localRect.height / 2);
        const occluded = !!(hitEl && hitEl !== el && !el.contains(hitEl) && !hitEl.contains(el) && !isLocalMaskOrTransparentOverlay(el, hitEl));
        const activeElBefore = getDeepActiveElement();
        const activeTagBefore = activeElBefore ? (activeElBefore.tagName || '').toLowerCase() : '';
        const activeIdBefore = activeElBefore ? (activeElBefore.id || '') : '';
        const tag = (el.tagName || '').toLowerCase();
        const inputType = tag === 'input' ? (el.type || 'text').toLowerCase() : '';
        const role = (el.getAttribute && el.getAttribute('role') ? el.getAttribute('role') : '').toLowerCase().trim();

        return {
            ok: true,
            ref: ref,
            label: label,
            tag: tag,
            inputType: inputType,
            role: role,
            cssX: cssX,
            cssY: cssY,
            vvWidth: vvWidth,
            vvHeight: vvHeight,
            vvScale: scale,
            vvOffsetLeft: offsetLeft,
            vvOffsetTop: offsetTop,
            outOfHorizontalBounds: outOfHorizontalBounds,
            dpr: window.devicePixelRatio || 1,
            revisionBefore: documentRevision,
            urlBefore: location.href,
            activeTagBefore: activeTagBefore,
            activeIdBefore: activeIdBefore,
            occluded: occluded,
            re_resolved: resolved.re_resolved,
            matchedBy: resolved.matchedBy,
            hit: {
                tag: el.tagName || '',
                text: cleanText(label, 60),
                occluded: occluded,
                rect: [Math.round(rect.left), Math.round(rect.top), Math.round(rect.width), Math.round(rect.height)]
            }
        };
    }

    function isEditableTextElement(el) {
        if (!el || !el.tagName) return false;
        const tag = (el.tagName || '').toLowerCase();
        if (tag === 'textarea') return true;
        if (tag === 'input') {
            const inputType = (el.type || 'text').toLowerCase();
            return inputType !== 'radio'
                && inputType !== 'checkbox'
                && inputType !== 'button'
                && inputType !== 'submit'
                && inputType !== 'reset'
                && inputType !== 'file'
                && inputType !== 'image'
                && inputType !== 'range'
                && inputType !== 'color';
        }
        if (el.isContentEditable) return true;
        try {
            const attr = el.getAttribute ? el.getAttribute('contenteditable') : null;
            if (attr !== null && attr.toLowerCase() !== 'false') {
                return true;
            }
            if (el.closest && el.closest('[contenteditable=""], [contenteditable="true"], [contenteditable="plaintext-only"]')) {
                return true;
            }
        } catch (e) {}
        return false;
    }

    function clearAccidentalSelection(targetOrOpts) {
        let targetEl = null;
        if (targetOrOpts && targetOrOpts.nodeType === 1) {
            targetEl = targetOrOpts;
        } else if (targetOrOpts && typeof targetOrOpts === 'object' && targetOrOpts.ref) {
            try {
                const resolved = resolveTargetElement({ ref: targetOrOpts.ref });
                if (resolved && resolved.ok && resolved.el) {
                    targetEl = resolved.el;
                }
            } catch (e) {}
        }
        const activeEl = getDeepActiveElement();
        if (isEditableTextElement(targetEl) || (!targetEl && isEditableTextElement(activeEl))) {
            return { ok: true, cleared: false, reason: 'EDITABLE_TARGET' };
        }
        let cleared = false;
        try {
            const doc = (targetEl && targetEl.ownerDocument) || document;
            const win = (doc && doc.defaultView) || window;
            const sel = win && typeof win.getSelection === 'function'
                ? win.getSelection()
                : (typeof window.getSelection === 'function' ? window.getSelection() : null);
            if (sel && !sel.isCollapsed && String(sel).length > 0) {
                sel.removeAllRanges();
                cleared = true;
            }
            if (win !== window && typeof window.getSelection === 'function') {
                const topSel = window.getSelection();
                if (topSel && !topSel.isCollapsed && String(topSel).length > 0) {
                    topSel.removeAllRanges();
                    cleared = true;
                }
            }
        } catch (e) {}
        return { ok: true, cleared: cleared };
    }

    function dispatchHumanClickSequence(el, cx, cy) {
        const elDoc = el.ownerDocument || document;
        const elWin = elDoc.defaultView || window;
        const opts = { bubbles: true, cancelable: true, view: elWin, clientX: cx, clientY: cy };
        try { el.dispatchEvent(new PointerEvent('pointerover', opts)); } catch (e) {}
        try { el.dispatchEvent(new MouseEvent('mouseover', opts)); } catch (e) {}
        try { el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
        try { el.dispatchEvent(new MouseEvent('mousedown', opts)); } catch (e) {}
        try { el.focus(); } catch (e) {}
        try { el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
        try { el.dispatchEvent(new MouseEvent('mouseup', opts)); } catch (e) {}
        try { el.click(); } catch (e) {
            el.dispatchEvent(new MouseEvent('click', opts));
        }
        clearAccidentalSelection(el);
    }

    // 10. JS Synthetic Click Fallback
    function jsClick(targetOpts) {
        const resolved = resolveTargetElement(targetOpts);
        if (!resolved.ok) {
            return resolved;
        }
        const el = resolved.el;
        const ref = resolved.ref || 'target';
        const revBefore = documentRevision;
        const urlBefore = location.href;
        const activeElBefore = getDeepActiveElement();
        const activeBefore = (activeElBefore ? (activeElBefore.tagName || '').toLowerCase() : '') +
            '#' + (activeElBefore ? (activeElBefore.id || '') : '');
        try {
            el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
        } catch (e) {}

        const rect = el.getBoundingClientRect();
        const cx = rect.left + rect.width / 2;
        const cy = rect.top + rect.height / 2;
        dispatchHumanClickSequence(el, cx, cy);

        if (somEnabled) {
            setTimeout(() => observe({ includeSom: true }), 120);
        }

        const revAfter = documentRevision;
        const urlAfter = location.href;
        const activeElAfter = getDeepActiveElement();
        const activeAfter = (activeElAfter ? (activeElAfter.tagName || '').toLowerCase() : '') +
            '#' + (activeElAfter ? (activeElAfter.id || '') : '');
        const domChanged = revAfter > revBefore;
        const urlChanged = urlBefore !== urlAfter;
        const focusChanged = activeBefore !== activeAfter;
        const effectChanged = domChanged || urlChanged || focusChanged;

        return {
            ok: true,
            ref: ref,
            label: extractElementLabel(el),
            strategy: 'DOM_SYNTHETIC',
            verified: effectChanged,
            revisionBefore: revBefore,
            revisionAfter: revAfter,
            re_resolved: resolved.re_resolved,
            matchedBy: resolved.matchedBy,
            hit: {
                ok: true,
                tag: el.tagName || '',
                text: cleanText(extractElementLabel(el), 60),
                occluded: false,
                strategy: 'DOM_SYNTHETIC'
            },
            effect: {
                changed: effectChanged,
                dom_mutations: Math.max(0, revAfter - revBefore),
                url_changed: urlChanged,
                focus_changed: focusChanged
            }
        };
    }

    function jsClickAt(cssX, cssY) {
        let x = Number(cssX);
        let y = Number(cssY);
        if (!Number.isFinite(x) || !Number.isFinite(y)) {
            return { ok: false, error: 'INVALID_COORDINATE' };
        }
        let doc = document;
        let el = doc.elementFromPoint(x, y);
        while (el && el.tagName && el.tagName.toLowerCase() === 'iframe') {
            try {
                const r = el.getBoundingClientRect();
                const idoc = el.contentDocument;
                if (!idoc) break;
                x -= (r.left + (el.clientLeft || 0));
                y -= (r.top + (el.clientTop || 0));
                doc = idoc;
                const inner = doc.elementFromPoint(x, y);
                if (!inner) break;
                el = inner;
            } catch (e) {
                break;
            }
        }
        if (!el) {
            return { ok: false, error: 'ELEMENT_NOT_FOUND', cssX: cssX, cssY: cssY };
        }
        const revBefore = documentRevision;
        const urlBefore = location.href;
        dispatchHumanClickSequence(el, x, y);
        const revAfter = documentRevision;
        const urlAfter = location.href;
        const domChanged = revAfter > revBefore;
        const urlChanged = urlBefore !== urlAfter;
        return {
            ok: true,
            strategy: 'DOM_ELEMENT_FROM_POINT',
            targetTag: (el.tagName || '').toLowerCase(),
            label: extractElementLabel(el),
            cssX: Math.round(cssX),
            cssY: Math.round(cssY),
            effect: {
                changed: domChanged || urlChanged,
                dom_mutations: Math.max(0, revAfter - revBefore),
                url_changed: urlChanged
            }
        };
    }

    function easeInOutCubic(t) {
        return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    }

    function buildHumanDragPlan(fx, fy, tx, ty, durationMs) {
        const effDur = Math.max(180, Math.min(3000, Number(durationMs) || 750));
        const dx = tx - fx;
        const dy = ty - fy;
        const dist = Math.hypot(dx, dy);
        const steps = Math.max(16, Math.min(32, Math.round(effDur / 28)));
        const startPauseMs = Math.round(45 + Math.random() * 40);
        const endPauseMs = Math.round(60 + Math.random() * 60);
        const moveBudget = Math.max(steps * 6, effDur - startPauseMs - endPauseMs);
        const arcAmp = dist >= 20 ? ((Math.random() < 0.5 ? -1 : 1) * (1.2 + Math.random() * 1.8)) : 0;
        const overshootPx = dist >= 12 ? (1.5 + Math.random() * 1.0) : 0;
        const ux = dist > 0.001 ? dx / dist : 0;
        const uy = dist > 0.001 ? dy / dist : 0;

        const rawWeights = [];
        let weightSum = 0;
        for (let i = 0; i < steps; i++) {
            const w = 0.7 + Math.random() * 0.65;
            rawWeights.push(w);
            weightSum += w;
        }

        const points = [];
        for (let i = 1; i <= steps; i++) {
            const t = i / steps;
            const eased = easeInOutCubic(t);
            let cx = fx + dx * eased;
            let cy = fy + dy * eased;
            if (i < steps) {
                const arc = arcAmp * Math.sin(Math.PI * t);
                const jitterY = (Math.random() * 3.0) - 1.5;
                cy += arc + jitterY;
                if (overshootPx > 0 && t >= 0.82 && i <= steps - 2) {
                    const overRatio = Math.sin(((t - 0.82) / 0.18) * Math.PI);
                    cx += ux * overshootPx * overRatio;
                    cy += uy * overshootPx * overRatio;
                }
            } else {
                cx = tx;
                cy = ty;
            }
            const delayMs = Math.max(4, Math.round((rawWeights[i - 1] / weightSum) * moveBudget));
            points.push({ x: cx, y: cy, delayMs: delayMs });
        }
        return {
            effDur: effDur,
            startPauseMs: startPauseMs,
            endPauseMs: endPauseMs,
            points: points
        };
    }

    function dispatchDragTouchAndPointer(el, elWin, phase, x, y) {
        const buttons = phase === 'end' ? 0 : 1;
        const ptrOpts = {
            bubbles: true,
            cancelable: true,
            view: elWin,
            clientX: x,
            clientY: y,
            buttons: buttons,
            pointerId: 1,
            pointerType: 'touch',
            isPrimary: true
        };
        const mouseOpts = {
            bubbles: true,
            cancelable: true,
            view: elWin,
            clientX: x,
            clientY: y,
            buttons: buttons
        };
        if (typeof elWin.Touch === 'function' && typeof elWin.TouchEvent === 'function') {
            try {
                const tObj = new elWin.Touch({
                    identifier: 0,
                    target: el,
                    clientX: x,
                    clientY: y,
                    screenX: x,
                    screenY: y,
                    pageX: x + (elWin.scrollX || 0),
                    pageY: y + (elWin.scrollY || 0),
                    radiusX: 12,
                    radiusY: 12,
                    force: phase === 'end' ? 0 : 1
                });
                const tType = phase === 'start' ? 'touchstart' : (phase === 'move' ? 'touchmove' : 'touchend');
                const activeTouches = phase === 'end' ? [] : [tObj];
                el.dispatchEvent(new elWin.TouchEvent(tType, {
                    bubbles: true,
                    cancelable: true,
                    view: elWin,
                    touches: activeTouches,
                    targetTouches: activeTouches,
                    changedTouches: [tObj]
                }));
            } catch (e) {}
        }
        if (phase === 'start') {
            try { el.dispatchEvent(new PointerEvent('pointerover', ptrOpts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mouseover', mouseOpts)); } catch (e) {}
            try { el.dispatchEvent(new PointerEvent('pointerdown', ptrOpts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mousedown', mouseOpts)); } catch (e) {}
        } else if (phase === 'move') {
            try { el.dispatchEvent(new PointerEvent('pointermove', ptrOpts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mousemove', mouseOpts)); } catch (e) {}
        } else {
            try { el.dispatchEvent(new PointerEvent('pointerup', ptrOpts)); } catch (e) {}
            try { el.dispatchEvent(new MouseEvent('mouseup', mouseOpts)); } catch (e) {}
        }
    }

    function jsDrag(fromCssX, fromCssY, toCssX, toCssY, durationMs) {
        const fx = Number(fromCssX);
        const fy = Number(fromCssY);
        const tx = Number(toCssX);
        const ty = Number(toCssY);
        if (!Number.isFinite(fx) || !Number.isFinite(fy) || !Number.isFinite(tx) || !Number.isFinite(ty)) {
            return { ok: false, error: 'INVALID_COORDINATE' };
        }
        const el = document.elementFromPoint(fx, fy) || document.body || document.documentElement;
        if (!el) {
            return { ok: false, error: 'ELEMENT_NOT_FOUND' };
        }
        const elDoc = el.ownerDocument || document;
        const elWin = elDoc.defaultView || window;
        const revBefore = documentRevision;
        const plan = buildHumanDragPlan(fx, fy, tx, ty, durationMs);
        dispatchDragTouchAndPointer(el, elWin, 'start', fx, fy);
        for (let i = 0; i < plan.points.length; i++) {
            const pt = plan.points[i];
            dispatchDragTouchAndPointer(el, elWin, 'move', pt.x, pt.y);
        }
        const endEl = document.elementFromPoint(tx, ty) || el;
        dispatchDragTouchAndPointer(endEl, elWin, 'end', tx, ty);
        const revAfter = documentRevision;
        return {
            ok: true,
            strategy: 'DOM_SYNTHETIC_DRAG',
            targetTag: (el.tagName || '').toLowerCase(),
            steps: plan.points.length,
            fromCssX: Math.round(fx),
            fromCssY: Math.round(fy),
            toCssX: Math.round(tx),
            toCssY: Math.round(ty),
            duration_ms: plan.effDur,
            dom_mutations: Math.max(0, revAfter - revBefore)
        };
    }

    function jsDragAsync(fromCssX, fromCssY, toCssX, toCssY, durationMs) {
        const fx = Number(fromCssX);
        const fy = Number(fromCssY);
        const tx = Number(toCssX);
        const ty = Number(toCssY);
        if (!Number.isFinite(fx) || !Number.isFinite(fy) || !Number.isFinite(tx) || !Number.isFinite(ty)) {
            return Promise.resolve({ ok: false, error: 'INVALID_COORDINATE' });
        }
        const el = document.elementFromPoint(fx, fy) || document.body || document.documentElement;
        if (!el) {
            return Promise.resolve({ ok: false, error: 'ELEMENT_NOT_FOUND' });
        }
        const elDoc = el.ownerDocument || document;
        const elWin = elDoc.defaultView || window;
        const revBefore = documentRevision;
        const plan = buildHumanDragPlan(fx, fy, tx, ty, durationMs);
        const sleep = (ms) => typeof setTimeout === 'function'
            ? new Promise((resolve) => setTimeout(resolve, ms))
            : Promise.resolve();

        return (async function () {
            dispatchDragTouchAndPointer(el, elWin, 'start', fx, fy);
            await sleep(plan.startPauseMs);
            for (let i = 0; i < plan.points.length; i++) {
                const pt = plan.points[i];
                await sleep(pt.delayMs);
                dispatchDragTouchAndPointer(el, elWin, 'move', pt.x, pt.y);
            }
            await sleep(plan.endPauseMs);
            const endEl = document.elementFromPoint(tx, ty) || el;
            dispatchDragTouchAndPointer(endEl, elWin, 'end', tx, ty);
            const revAfter = documentRevision;
            return {
                ok: true,
                strategy: 'DOM_SYNTHETIC_DRAG_ASYNC',
                targetTag: (el.tagName || '').toLowerCase(),
                steps: plan.points.length,
                fromCssX: Math.round(fx),
                fromCssY: Math.round(fy),
                toCssX: Math.round(tx),
                toCssY: Math.round(ty),
                duration_ms: plan.effDur,
                dom_mutations: Math.max(0, revAfter - revBefore)
            };
        })();
    }

    // 10. React / Vue Safe Form Input Setter (Zero Soft-Keyboard Popup)
    function setSingleFieldValue(el, text, clear) {
        const tag = (el.tagName || '').toLowerCase();
        const finalText = clear === false ? ((el.value || '') + text) : String(text);

        if (tag === 'input' || tag === 'textarea') {
            const elDoc = el.ownerDocument || document;
            const elWin = elDoc.defaultView || window;
            const ctorName = tag === 'textarea' ? 'HTMLTextAreaElement' : 'HTMLInputElement';
            const ctor = (elWin && elWin[ctorName]) ? elWin[ctorName] : window[ctorName];
            const proto = ctor ? ctor.prototype : null;
            const descriptor = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
            const previousValue = el.value;

            // 1. Dispatch beforeinput (for modern React, Vue, Lexical, and Web components)
            try {
                el.dispatchEvent(new InputEvent('beforeinput', {
                    bubbles: true,
                    cancelable: true,
                    inputType: clear === false ? 'insertText' : 'insertReplacementText',
                    data: finalText
                }));
            } catch (e) {}

            // 2. Set value via prototype descriptor or direct assignment
            try {
                if (descriptor && descriptor.set) {
                    descriptor.set.call(el, finalText);
                } else {
                    el.value = finalText;
                }
            } catch (e) {
                try {
                    el.value = finalText;
                } catch (e2) {}
            }

            // 3. Reset React 16-19 internal _valueTracker so controlled inputs detect the change
            const rawEl = el.wrappedJSObject || el;
            if (rawEl && rawEl._valueTracker) {
                try {
                    rawEl._valueTracker.setValue(previousValue);
                } catch (e) {}
            }

            // 4. Dispatch standard input & change events
            try {
                el.dispatchEvent(new Event('input', { bubbles: true, cancelable: true }));
                el.dispatchEvent(new Event('change', { bubbles: true, cancelable: true }));
            } catch (e) {}
            return true;
        } else if (el.isContentEditable || el.getAttribute('contenteditable') === 'true' || el.getAttribute('role') === 'textbox') {
            try {
                el.focus();
            } catch (e) {}

            // 1. Dispatch beforeinput
            try {
                el.dispatchEvent(new InputEvent('beforeinput', {
                    bubbles: true,
                    cancelable: true,
                    inputType: clear === false ? 'insertText' : 'insertReplacementText',
                    data: finalText
                }));
            } catch (e) {}

            let applied = false;
            const elDoc = el.ownerDocument || document;
            try {
                if (clear !== false) {
                    elDoc.execCommand('selectAll', false, null);
                }
                applied = elDoc.execCommand('insertText', false, finalText);
            } catch (e) {}

            const currentVal = (el.innerText !== undefined ? el.innerText : (el.textContent || '')).trim();
            if (!applied || (!currentVal.includes(finalText.trim()) && currentVal !== finalText)) {
                try {
                    if (clear === false) {
                        el.innerText = (el.innerText || '') + finalText;
                    } else {
                        el.innerText = finalText;
                    }
                } catch (e) {}
            }

            try {
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
            } catch (e) {}
            return true;
        }
        return false;
    }

    function fill(targetOpts, text, clear, submit) {
        const resolved = resolveTargetElement(targetOpts);
        if (!resolved.ok) {
            return resolved;
        }
        const el = resolved.el;
        const ref = resolved.ref || 'target';
        const revBefore = documentRevision;

        // 1. Pre-check: Reject disabled elements
        if (el.disabled || el.getAttribute('aria-disabled') === 'true') {
            return {
                ok: false,
                error: 'ELEMENT_DISABLED',
                ref: ref,
                message: 'Element ' + ref + ' is disabled and cannot accept input.'
            };
        }

        // 2. Pre-check: Reject read-only elements
        if (el.readOnly || el.getAttribute('aria-readonly') === 'true' || el.getAttribute('readonly') !== null) {
            return {
                ok: false,
                error: 'ELEMENT_READONLY',
                ref: ref,
                message: 'Element ' + ref + ' is read-only and cannot be modified.'
            };
        }

        // 3. Pre-check: Reject non-fillable input types (file, checkbox, radio, buttons)
        const tag = (el.tagName || '').toLowerCase();
        if (tag === 'input') {
            const inputType = (el.type || 'text').toLowerCase();
            if (inputType === 'file') {
                return {
                    ok: false,
                    error: 'FILE_INPUT_NOT_SUPPORTED',
                    ref: ref,
                    message: 'Element ' + ref + ' is a file input. Use browser(action="upload") instead of fill.'
                };
            }
            if (inputType === 'checkbox' || inputType === 'radio') {
                return {
                    ok: false,
                    error: 'INVALID_INPUT_TYPE',
                    ref: ref,
                    message: 'Element ' + ref + ' is a ' + inputType + '. Use click instead of fill.'
                };
            }
            if (inputType === 'button' || inputType === 'submit' || inputType === 'reset') {
                return {
                    ok: false,
                    error: 'BUTTON_NOT_EDITABLE',
                    ref: ref,
                    message: 'Element ' + ref + ' is a ' + inputType + ' button. Use click instead of fill.'
                };
            }
        }

        // 4. Pre-check: Target must be input, textarea, or contenteditable
        const isContentEditable = !!(el.isContentEditable || el.getAttribute('contenteditable') === 'true' || el.getAttribute('role') === 'textbox');
        if (tag !== 'input' && tag !== 'textarea' && !isContentEditable) {
            return {
                ok: false,
                error: 'NOT_EDITABLE',
                ref: ref,
                message: 'Element ' + ref + ' (<' + tag + '>) is not an input, textarea, or contenteditable element.'
            };
        }

        try {
            el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
        } catch (e) {}

        const expectedText = clear === false ? ((el.value || el.innerText || '') + text) : String(text);
        const applied = setSingleFieldValue(el, text, clear !== false);
        if (!applied) {
            return {
                ok: false,
                error: 'NOT_EDITABLE',
                ref: ref,
                message: 'Element ' + ref + ' failed to accept input setter.'
            };
        }

        // 5. Readback Verification: Read actual value from the element and compare with expected input
        let actualValue = '';
        if (tag === 'input' || tag === 'textarea') {
            actualValue = el.value !== undefined ? String(el.value) : '';
        } else {
            actualValue = (el.innerText !== undefined ? el.innerText : (el.textContent || '')).trim();
        }

        const isSensitive = isSensitiveInput(el);
        let verified = false;

        if (isSensitive) {
            // Sensitive fields (passwords): verify value is present if non-empty expected, mask in receipt
            verified = (expectedText === '') ? (actualValue === '') : (actualValue.length > 0);
        } else if (expectedText === '') {
            // Clearing field
            verified = (actualValue === '');
        } else {
            // Robust multi-mode matching:
            // - Exact match: actualValue === expectedText
            // - Trimmed match: actualValue.trim() === expectedText.trim()
            // - Whitespace-normalized match (handles rich text editors inserting non-breaking spaces or linebreaks)
            // - Substring containment (for auto-formatting inputs e.g. phone masks "+86 138-0000" containing "1380000")
            // - MaxLength truncation match
            const normActual = actualValue.replace(/\s+/g, ' ').trim();
            const normExpected = expectedText.replace(/\s+/g, ' ').trim();
            const compactActual = actualValue.replace(/[\s\-_()+]/g, '');
            const compactExpected = expectedText.replace(/[\s\-_()+]/g, '');

            if (actualValue === expectedText || normActual === normExpected) {
                verified = true;
            } else if (compactExpected.length > 0 && (compactActual === compactExpected || compactActual.includes(compactExpected))) {
                verified = true;
            } else if (normActual.includes(normExpected) || actualValue.includes(expectedText)) {
                verified = true;
            } else if (el.maxLength > 0 && normActual === normExpected.substring(0, el.maxLength)) {
                verified = true;
            }
        }

        if (!verified) {
            return {
                ok: false,
                error: 'VERIFICATION_FAILED',
                ref: ref,
                expected: isSensitive ? '***' : (expectedText.length > 80 ? expectedText.substring(0, 77) + '...' : expectedText),
                actual: isSensitive ? '***' : (actualValue.length > 80 ? actualValue.substring(0, 77) + '...' : actualValue),
                message: 'Fill verification failed on ' + ref + ': expected "' +
                    (isSensitive ? '***' : expectedText) + '", but read back "' + (isSensitive ? '***' : actualValue) + '".'
            };
        }

        if (submit) {
            const keyOpts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
            el.dispatchEvent(new KeyboardEvent('keydown', keyOpts));
            el.dispatchEvent(new KeyboardEvent('keypress', keyOpts));
            el.dispatchEvent(new KeyboardEvent('keyup', keyOpts));
            if (el.form) {
                try {
                    if (typeof el.form.requestSubmit === 'function') {
                        el.form.requestSubmit();
                    } else {
                        el.form.submit();
                    }
                } catch (e) {}
            }
        }

        if (somEnabled) {
            setTimeout(() => observe({ includeSom: true }), 100);
        }

        return {
            ok: true,
            ref: ref,
            value: isSensitive ? '***' : actualValue,
            verified: true,
            submitted: !!submit,
            revisionBefore: revBefore,
            revisionAfter: documentRevision,
            re_resolved: resolved.re_resolved,
            matchedBy: resolved.matchedBy
        };
    }

    function fillForm(fields, submitLast) {
        if (!Array.isArray(fields)) {
            return { ok: false, error: 'INVALID_FIELDS' };
        }
        const results = [];
        for (let i = 0; i < fields.length; i++) {
            const f = fields[i];
            const isLast = (i === fields.length - 1) && !!submitLast;
            results.push(fill(f, f.text || f.value || '', f.clear !== false, isLast || !!f.submit));
        }
        return { ok: true, results: results, revision: documentRevision };
    }

    // 11. Select Option in <select> Dropdown
    function selectOption(targetOpts, valueOrLabel) {
        const resolved = resolveTargetElement(targetOpts);
        if (!resolved.ok) {
            return resolved;
        }
        const el = resolved.el;
        const ref = resolved.ref || 'target';
        if ((el.tagName || '').toLowerCase() !== 'select') {
            return { ok: false, error: 'NOT_SELECT_ELEMENT', ref: ref };
        }
        const target = String(valueOrLabel).trim();
        let matchedIdx = -1;
        for (let i = 0; i < el.options.length; i++) {
            const opt = el.options[i];
            if (opt.value === target || opt.text.trim() === target || String(i) === target) {
                matchedIdx = i;
                break;
            }
        }
        if (matchedIdx === -1) {
            return { ok: false, error: 'OPTION_NOT_FOUND', target: target };
        }
        el.selectedIndex = matchedIdx;
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        return {
            ok: true,
            ref: ref,
            selectedValue: el.options[matchedIdx].value,
            selectedText: el.options[matchedIdx].text,
            re_resolved: resolved.re_resolved,
            matchedBy: resolved.matchedBy
        };
    }

    // 12. Page & Container Scroll
    function scroll(direction, amount, targetRef) {
        const dir = (direction || 'down').toLowerCase();
        const factor = typeof amount === 'number' ? amount : 0.75;
        let container = window;
        if (targetRef) {
            const refStr = String(targetRef).trim();
            const resolved = /^e\d+$/.test(refStr)
                ? resolveTargetElement({ ref: refStr })
                : resolveTargetElement({ selector: refStr });
            if (resolved.ok && resolved.el) {
                container = resolved.el;
            } else {
                return {
                    ok: false,
                    error: resolved.error || 'ELEMENT_NOT_FOUND',
                    message: resolved.message || ('Could not resolve scroll container: ' + refStr)
                };
            }
        }
        const vh = window.innerHeight || 640;
        const vw = window.innerWidth || 360;

        let dx = 0;
        let dy = 0;
        if (dir === 'down') dy = Math.round(vh * factor);
        else if (dir === 'up') dy = -Math.round(vh * factor);
        else if (dir === 'right') dx = Math.round(vw * factor);
        else if (dir === 'left') dx = -Math.round(vw * factor);
        else if (dir === 'top') {
            if (container === window) {
                window.scrollTo({ top: 0, behavior: 'instant' });
            } else {
                container.scrollTop = 0;
            }
        } else if (dir === 'bottom') {
            if (container === window) {
                const fullH = Math.max(
                    document.documentElement ? document.documentElement.scrollHeight : 0,
                    document.body ? document.body.scrollHeight : 0
                );
                window.scrollTo({ top: fullH, behavior: 'instant' });
            } else {
                container.scrollTop = container.scrollHeight;
            }
        } else if (container === window) {
            // No-op for unrecognized direction
        }

        if (dir !== 'top' && dir !== 'bottom') {
            if (container === window) {
                window.scrollBy({ left: dx, top: dy, behavior: 'instant' });
            } else {
                container.scrollLeft += dx;
                container.scrollTop += dy;
            }
        }

        if (somEnabled) {
            setTimeout(() => observe({ includeSom: true }), 100);
        }

        return {
            ok: true,
            direction: dir,
            scrollY: Math.round(container === window
                ? (window.scrollY || (document.documentElement ? document.documentElement.scrollTop : 0) || 0)
                : container.scrollTop)
        };
    }

    function setSomHighlight(enable) {
        somEnabled = !!enable;
        if (somEnabled) {
            return observe({ includeSom: true });
        } else {
            clearSomOverlay();
            return { ok: true, somEnabled: false };
        }
    }

    function getState() {
        const activeEl = getDeepActiveElement();
        return {
            ok: true,
            url: location.href,
            title: document.title || '',
            revision: documentRevision,
            msSinceLastMutation: Date.now() - lastMutationTime,
            activeTag: activeEl ? (activeEl.tagName || '').toLowerCase() : '',
            activeId: activeEl ? (activeEl.id || '') : '',
            somEnabled: somEnabled,
            desktopSpoofEnabled: desktopSpoofEnabled
        };
    }

    let waitBaselineStartTime = 0;

    function checkCondition(cond, target, quietMs, isFirst) {
        cond = (cond || '').toLowerCase();
        const now = Date.now();
        const effectiveQuietMs = Math.max(50, typeof quietMs === 'number' ? quietMs : 300);

        if (isFirst || !waitBaselineStartTime) {
            waitBaselineStartTime = now;
        }

        const elapsedSinceStart = now - waitBaselineStartTime;
        const elapsedSinceMutation = now - lastMutationTime;

        if (cond === 'stable') {
            const windowElapsedSatisfied = elapsedSinceStart >= effectiveQuietMs;
            const quietSatisfied = elapsedSinceMutation >= effectiveQuietMs;
            const satisfied = windowElapsedSatisfied && quietSatisfied;

            return {
                ok: true,
                satisfied: satisfied,
                msSinceMutation: elapsedSinceMutation,
                windowElapsed: elapsedSinceStart,
                quietMs: effectiveQuietMs,
                revision: documentRevision
            };
        }

        if (cond === 'networkidle' || cond === 'load' || cond === 'complete') {
            const ready = document.readyState === 'complete';
            const windowElapsedSatisfied = elapsedSinceStart >= effectiveQuietMs;
            const quietSatisfied = elapsedSinceMutation >= effectiveQuietMs;
            return {
                ok: true,
                satisfied: ready && windowElapsedSatisfied && quietSatisfied,
                readyState: document.readyState,
                msSinceMutation: elapsedSinceMutation,
                windowElapsed: elapsedSinceStart,
                quietMs: effectiveQuietMs
            };
        }
        if (cond === 'selector') {
            if (!target) return { ok: false, error: 'Target selector required' };
            try {
                const el = querySelectorDeep(target);
                const satisfied = !!(el && (el.offsetWidth > 0 || el.offsetHeight > 0 || (el.getClientRects && el.getClientRects().length > 0)));
                return { ok: true, satisfied: satisfied };
            } catch (e) {
                return { ok: false, error: String(e) };
            }
        }
        if (cond === 'text') {
            if (!target) return { ok: false, error: 'Target text required' };
            return { ok: true, satisfied: containsDeepText(target) };
        }
        if (cond === 'gone') {
            if (!target) return { ok: false, error: 'Target required for gone condition' };
            let found = false;
            try {
                const el = querySelectorDeep(target);
                if (el && (el.offsetWidth > 0 || el.offsetHeight > 0 || (el.getClientRects && el.getClientRects().length > 0))) {
                    found = true;
                }
            } catch (ignored) {}
            if (!found && containsDeepText(target)) {
                found = true;
            }
            return { ok: true, satisfied: !found };
        }
        return { ok: false, error: 'Unknown condition: ' + cond };
    }

    function pressKey(keyName, targetRef) {
        const k = String(keyName || 'Enter').trim() || 'Enter';
        const KEY_MAP = {
            Enter: { key: 'Enter', code: 'Enter', keyCode: 13 },
            Tab: { key: 'Tab', code: 'Tab', keyCode: 9 },
            Escape: { key: 'Escape', code: 'Escape', keyCode: 27 },
            Backspace: { key: 'Backspace', code: 'Backspace', keyCode: 8 },
            ArrowDown: { key: 'ArrowDown', code: 'ArrowDown', keyCode: 40 },
            ArrowUp: { key: 'ArrowUp', code: 'ArrowUp', keyCode: 38 },
            ArrowLeft: { key: 'ArrowLeft', code: 'ArrowLeft', keyCode: 37 },
            ArrowRight: { key: 'ArrowRight', code: 'ArrowRight', keyCode: 39 },
            Space: { key: ' ', code: 'Space', keyCode: 32 }
        };
        const spec = KEY_MAP[k] || { key: k, code: k, keyCode: k.length === 1 ? k.charCodeAt(0) : 0 };
        let el = null;
        if (targetRef && String(targetRef).trim()) {
            const refStr = String(targetRef).trim();
            const resolved = /^e\d+$/.test(refStr)
                ? resolveTargetElement({ ref: refStr })
                : resolveTargetElement({ selector: refStr });
            if (resolved && resolved.ok && resolved.el) {
                el = resolved.el;
                try { el.focus(); } catch (e) {}
            }
        }
        if (!el) {
            el = getDeepActiveElement() || document.body || document.documentElement;
        }
        if (!el) {
            return { ok: false, error: 'NO_ACTIVE_ELEMENT', key: k };
        }
        const elDoc = el.ownerDocument || document;
        const elWin = elDoc.defaultView || window;
        const revBefore = documentRevision;
        const evOpts = {
            key: spec.key,
            code: spec.code,
            keyCode: spec.keyCode,
            which: spec.keyCode,
            bubbles: true,
            cancelable: true,
            view: elWin
        };
        const kdOk = el.dispatchEvent(new KeyboardEvent('keydown', evOpts));
        if (spec.key === 'Enter' || spec.key.length === 1) {
            el.dispatchEvent(new KeyboardEvent('keypress', evOpts));
        }

        let submitted = false;
        let focusMoved = false;
        const tag = (el.tagName || '').toLowerCase();

        if (spec.key === 'Enter' && kdOk) {
            if (tag === 'button' || (tag === 'input' && (el.type === 'submit' || el.type === 'button')) || tag === 'a') {
                try { el.click(); submitted = true; } catch (e) {}
            } else if (el.form) {
                try {
                    if (typeof el.form.requestSubmit === 'function') {
                        el.form.requestSubmit();
                    } else {
                        el.form.submit();
                    }
                    submitted = true;
                } catch (e) {}
            }
        } else if (spec.key === 'Backspace' && kdOk && (tag === 'input' || tag === 'textarea')) {
            if (!el.disabled && !el.readOnly) {
                const cur = String(el.value || '');
                const start = typeof el.selectionStart === 'number' ? el.selectionStart : cur.length;
                const end = typeof el.selectionEnd === 'number' ? el.selectionEnd : cur.length;
                let nextVal = cur;
                if (end > start) {
                    nextVal = cur.slice(0, start) + cur.slice(end);
                } else if (start > 0) {
                    nextVal = cur.slice(0, start - 1) + cur.slice(start);
                }
                setSingleFieldValue(el, nextVal, true);
            }
        } else if (spec.key === 'Tab' && kdOk) {
            try {
                const focusables = querySelectorAllDeep(
                    'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
                ).filter((n) => {
                    try {
                        const st = window.getComputedStyle(n);
                        const r = n.getBoundingClientRect();
                        return st.display !== 'none' && st.visibility !== 'hidden' && r.width > 0 && r.height > 0;
                    } catch (e) { return false; }
                });
                const idx = focusables.indexOf(el);
                if (idx >= 0 && idx + 1 < focusables.length) {
                    focusables[idx + 1].focus();
                    focusMoved = true;
                } else if (idx < 0 && focusables.length > 0) {
                    focusables[0].focus();
                    focusMoved = true;
                }
            } catch (e) {}
        }

        el.dispatchEvent(new KeyboardEvent('keyup', evOpts));
        const activeAfter = getDeepActiveElement();
        return {
            ok: true,
            key: spec.key,
            targetTag: tag,
            targetId: el.id || '',
            submitted: submitted,
            focusMoved: focusMoved,
            activeTagAfter: activeAfter ? (activeAfter.tagName || '').toLowerCase() : '',
            revisionBefore: revBefore,
            revisionAfter: documentRevision
        };
    }

    function readPage(selectorOrOpts, maxChars, includeLinks) {
        let selector = selectorOrOpts;
        if (selectorOrOpts && typeof selectorOrOpts === 'object') {
            selector = selectorOrOpts.selector;
            maxChars = selectorOrOpts.maxChars;
            includeLinks = selectorOrOpts.includeLinks;
        }
        const cap = (typeof maxChars === 'number' && maxChars > 0) ? Math.min(50000, Math.floor(maxChars)) : 8000;
        const wantLinks = includeLinks !== false;
        let root = null;
        let scoped = false;
        if (selector && String(selector).trim()) {
            try {
                root = querySelectorDeep(String(selector).trim());
                if (root) scoped = true;
            } catch (e) {}
        }
        if (!root) {
            root = document.querySelector('main, article, [role="main"]') || document.body || document.documentElement;
        }
        if (!root) {
            return { ok: false, error: 'NO_BODY', url: location.href, title: document.title || '' };
        }

        const NOISE_TAGS = new Set(['script', 'style', 'noscript', 'svg', 'template', 'nav', 'aside', 'header', 'footer']);
        const BLOCK_NL = new Set(['p', 'div', 'li', 'tr', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'section', 'article', 'blockquote', 'pre', 'br', 'hr']);

        function extractClean(startNode, skipChrome) {
            const chunks = [];
            let totalLen = 0;
            const limitScan = cap * 4;
            const stack = [startNode];
            let steps = 0;
            while (stack.length > 0 && totalLen < limitScan && ++steps < 100000) {
                const node = stack.pop();
                if (!node) continue;
                if (node.__nl) {
                    if (chunks.length > 0 && chunks[chunks.length - 1] !== '\n') {
                        chunks.push('\n');
                        totalLen++;
                    }
                    continue;
                }
                if (node.nodeType === 3) {
                    const txt = String(node.nodeValue || '').replace(/\s+/g, ' ');
                    if (txt.trim()) {
                        chunks.push(txt);
                        totalLen += txt.length;
                    }
                    continue;
                }
                if (node.nodeType !== 1) {
                    const cn = node.childNodes;
                    if (cn) {
                        for (let i = cn.length - 1; i >= 0; i--) stack.push(cn[i]);
                    }
                    continue;
                }
                if (node.id === SOM_OVERLAY_ID) continue;
                const tag = (node.tagName || '').toLowerCase();
                if (tag === 'script' || tag === 'style' || tag === 'noscript' || tag === 'svg' || tag === 'template') continue;
                if (skipChrome && NOISE_TAGS.has(tag)) continue;
                if (node.hidden || (node.hasAttribute && node.hasAttribute('hidden'))) continue;
                if (node.style && (node.style.display === 'none' || node.style.visibility === 'hidden')) continue;
                try {
                    const st = window.getComputedStyle(node);
                    if (st && (st.display === 'none' || st.visibility === 'hidden')) continue;
                } catch (e) {}

                const isBlock = BLOCK_NL.has(tag);
                if (isBlock) {
                    stack.push({ __nl: true });
                }
                const cn = node.childNodes;
                if (cn && cn.length > 0) {
                    for (let i = cn.length - 1; i >= 0; i--) stack.push(cn[i]);
                }
                const shadow = node.shadowRoot || node.__acidShadowRoot;
                if (shadow) stack.push(shadow);
                if (isBlock && tag !== 'br' && tag !== 'hr') {
                    stack.push({ __nl: true });
                }
            }
            return chunks.join('').replace(/[ \t]+\n/g, '\n').replace(/\n{3,}/g, '\n\n').replace(/ {2,}/g, ' ').trim();
        }

        function extractDeduplicatedVisibleLines(startNode) {
            if (!startNode) return '';
            const rawInner = (typeof startNode.innerText === 'string' && startNode.innerText.trim().length > 0)
                ? startNode.innerText
                : extractClean(startNode, false);
            if (!rawInner) return '';
            const rawLines = rawInner.split(/\r?\n/);
            const seen = new Set();
            const outLines = [];
            for (let i = 0; i < rawLines.length; i++) {
                const line = rawLines[i].replace(/\s+/g, ' ').trim();
                if (!line) continue;
                if (seen.has(line)) continue;
                seen.add(line);
                outLines.push(line);
            }
            return outLines.join('\n').trim();
        }

        let fullText = extractClean(root, !scoped);
        const bodyInnerLen = (document.body && typeof document.body.innerText === 'string')
            ? document.body.innerText.trim().length
            : 0;
        if (!scoped && document.body && (fullText.length < 120 || (bodyInnerLen > 160 && fullText.length * 3 < bodyInnerLen))) {
            const bodyClean = extractClean(document.body, false);
            if (bodyClean.length > fullText.length) {
                fullText = bodyClean;
            }
            if (fullText.length < 120 || (bodyInnerLen > 160 && fullText.length * 3 < bodyInnerLen)) {
                const deduped = extractDeduplicatedVisibleLines(document.body);
                if (deduped.length > fullText.length) {
                    fullText = deduped;
                }
            }
        } else if (fullText.length < 120 && root) {
            const dedupedScoped = extractDeduplicatedVisibleLines(root);
            if (dedupedScoped.length > fullText.length) {
                fullText = dedupedScoped;
            }
        }
        const totalChars = fullText.length;
        const truncated = totalChars > cap;
        const content = truncated ? fullText.slice(0, cap) : fullText;

        const links = [];
        if (wantLinks) {
            const seenHref = new Set();
            const anchors = (root.querySelectorAll ? root.querySelectorAll('a[href]') : []) || [];
            for (let i = 0; i < anchors.length && links.length < 40; i++) {
                const a = anchors[i];
                const href = a.href || a.getAttribute('href') || '';
                if (!href || href === '#' || href.startsWith('javascript:')) continue;
                if (seenHref.has(href)) continue;
                const txt = cleanText(extractVisibleText(a, 100, null), 80);
                if (!txt) continue;
                seenHref.add(href);
                links.push({ text: txt, href: href });
            }
        }

        return {
            ok: true,
            title: document.title || '',
            url: location.href,
            totalChars: totalChars,
            totalLength: totalChars,
            truncated: truncated,
            content: content,
            text: content,
            links: links
        };
    }

    window.__acidBridge = {
        __initialized: true,
        observe: observe,
        prepareClick: prepareClick,
        jsClick: jsClick,
        jsClickAt: jsClickAt,
        jsDrag: jsDrag,
        jsDragAsync: jsDragAsync,
        fill: fill,
        fillForm: fillForm,
        selectOption: selectOption,
        scroll: scroll,
        pressKey: pressKey,
        readPage: readPage,
        setSomHighlight: setSomHighlight,
        setSomEnabled: setSomHighlight,
        enforceDesktopViewport: enforceDesktopViewport,
        clearSomOverlay: clearSomOverlay,
        clearAccidentalSelection: clearAccidentalSelection,
        isEditableTextElement: isEditableTextElement,
        getState: getState,
        checkCondition: checkCondition
    };
})();

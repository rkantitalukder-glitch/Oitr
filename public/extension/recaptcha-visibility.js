// recaptcha-visibility.js — frame-safe visibility tracker for Meta AI, Muse AI, Shadow DOM & nested iframes.
// Important: sibling/child frames (e.g. anchor iframe) MUST NOT overwrite another frame's `true` with `false`.
(function () {
  'use strict';

  var isTopFrame = false;
  try { isTopFrame = (window === window.top); } catch (e) { isTopFrame = false; }

  var wasImageOwned = false;
  var wasWidgetOwned = false;

  async function kvSet(key, value, tabSpecific) {
    return new Promise((resolve) => {
      try {
        chrome.runtime.sendMessage({
          type: 'KV_SET',
          label: { key: key, value: value, tab_specific: !!tabSpecific }
        }, () => resolve(true));
      } catch (e) {
        resolve(true);
      }
    });
  }

  function queryDeep(selector) {
    var results = [];
    try {
      results = Array.from(document.querySelectorAll(selector));
    } catch (e) {}
    var seenRoots = new Set([document]);
    var visit = function (root, depth) {
      if (!root || depth > 6 || typeof root.querySelectorAll !== 'function') return;
      if (root !== document) {
        try {
          results.push.apply(results, Array.from(root.querySelectorAll(selector)));
        } catch (e) {}
      }
      var all;
      try {
        all = root.querySelectorAll('*');
      } catch (e) {
        return;
      }
      var cap = Math.min(all.length, 450);
      for (var i = 0; i < cap; i++) {
        var node = all[i];
        if (node && node.shadowRoot && !seenRoots.has(node.shadowRoot)) {
          seenRoots.add(node.shadowRoot);
          visit(node.shadowRoot, depth + 1);
        }
      }
    };
    visit(document, 0);
    return results;
  }

  function isElementVisible(el) {
    if (!el || !el.isConnected) return false;
    try {
      var cur = el;
      while (cur && cur.nodeType === 1) {
        var st = window.getComputedStyle(cur);
        if (st && (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05)) {
          return false;
        }
        cur = cur.parentElement;
      }
      var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
      if (rect && rect.width > 10 && rect.height > 10) return true;
      return (el.offsetHeight || 0) > 10 && (el.offsetWidth || 0) > 10;
    } catch (e) {
      return (el.offsetHeight || 0) > 0;
    }
  }

  async function checkVisibility() {
    var href = '';
    try { href = String(window.location.href || '').toLowerCase(); } catch (e) {}

    var imageIframes = queryDeep(
      'iframe[src*="/recaptcha/api2/bframe"], iframe[src*="/recaptcha/enterprise/bframe"], iframe[src*="recaptcha"][src*="bframe"]'
    );
    var anchorIframes = queryDeep(
      'iframe[src*="/recaptcha/api2/anchor"], iframe[src*="/recaptcha/enterprise/anchor"], iframe[src*="recaptcha"][src*="anchor"]'
    );

    var imageVisible = imageIframes.some(isElementVisible);
    var widgetVisible = anchorIframes.some(isElementVisible);

    // Self-detection inside the bframe itself (works even under nested/Shadow DOM wrappers on Muse AI)
    if (!imageVisible && href.indexOf('recaptcha') !== -1 && href.indexOf('bframe') !== -1) {
      var challengeEl = document.querySelector(
        '#rc-imageselect, table.rc-imageselect-table, .rc-imageselect-challenge, .rc-imageselect-tile'
      );
      if (challengeEl && isElementVisible(challengeEl)) {
        imageVisible = true;
      }
    }

    // Self-detection inside the anchor checkbox frame (only report true while unchecked)
    if (!widgetVisible && href.indexOf('recaptcha') !== -1 && href.indexOf('anchor') !== -1) {
      var anchorEl = document.querySelector('#recaptcha-anchor, .recaptcha-checkbox-border');
      var checked = anchorEl && anchorEl.getAttribute && anchorEl.getAttribute('aria-checked') === 'true';
      if (anchorEl && !checked && isElementVisible(anchorEl)) {
        widgetVisible = true;
      }
    }

    if (imageVisible) {
      wasImageOwned = true;
      await kvSet('recaptcha_image_visible', true, true);
    } else if (wasImageOwned) {
      wasImageOwned = false;
      await kvSet('recaptcha_image_visible', false, true);
    } else if (isTopFrame && imageIframes.length > 0 && href.indexOf('recaptcha') === -1) {
      // Top frame sees hidden/closed bframe -> safe to mark false if it exists in DOM
      await kvSet('recaptcha_image_visible', false, true);
    }

    if (widgetVisible) {
      wasWidgetOwned = true;
      await kvSet('recaptcha_widget_visible', true, true);
    } else if (wasWidgetOwned) {
      wasWidgetOwned = false;
      await kvSet('recaptcha_widget_visible', false, true);
    }
  }

  (async () => {
    while (true) {
      if (chrome.runtime && chrome.runtime.id) {
        try { await checkVisibility(); } catch (e) {}
      }
      await new Promise(r => setTimeout(r, 650));
    }
  })();
})();
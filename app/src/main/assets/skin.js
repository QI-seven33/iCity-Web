(function () {
  var d = document;
  var body = d.body;
  if (!body) return;

  /* isolate cover / login pages for the stylesheet */
  if (d.querySelector('.icty-welcome')) body.classList.add('icity-welcome-page');
  if (d.querySelector('.login-box')) body.classList.add('icity-login-page');

  /* login helpers: let the system password manager and IME action key work */
  var login = d.querySelector('input[name="icty_user[login]"]');
  var pass = d.querySelector('input[name="icty_user[password]"]');
  if (login) {
    login.setAttribute('autocomplete', 'username');
    login.setAttribute('autocapitalize', 'none');
    login.setAttribute('autocorrect', 'off');
    login.setAttribute('spellcheck', 'false');
    login.setAttribute('enterkeyhint', 'next');
    login.removeAttribute('autofocus');
    if (d.activeElement === login) login.blur();
  }
  if (pass) {
    pass.setAttribute('autocomplete', 'current-password');
    pass.setAttribute('enterkeyhint', 'go');
  }

  /* inside the app the cover is a sign-in screen, not a web landing page */
  var coverTitle = d.querySelector('.icty-welcome .head-cells > .cell:last-child h4');
  if (coverTitle && /网页版/.test(coverTitle.textContent || '')) {
    coverTitle.textContent = '登入 iCity';
  }

  /* Reply header: the site pins .meta-top (time + menu) absolutely at the
     top right of each reply but never limits a.user, so narrow screens let
     a long nickname run under the time. Measure the real gap per item and
     cap the nickname to one line (the stylesheet keeps a CSS-only fallback). */
  var fitTimer = 0;
  function fitReplyNames() {
    fitTimer = 0;
    var items = d.querySelectorAll('ul.replies-list > li');
    for (var i = 0; i < items.length; i++) {
      var li = items[i];
      var name = li.querySelector('.line a.user') || li.querySelector('a.user');
      if (!name) continue;
      var meta = li.querySelector('.meta-top');
      name.style.maxWidth = '';
      if (!meta || !meta.offsetWidth) continue;
      var room = meta.getBoundingClientRect().left - name.getBoundingClientRect().left - 10;
      if (room > 24) name.style.maxWidth = Math.floor(room) + 'px';
    }
  }
  function queueFit() {
    if (fitTimer) return;
    fitTimer = setTimeout(fitReplyNames, 40);
  }
  queueFit();
  if (d.readyState === 'loading') d.addEventListener('DOMContentLoaded', queueFit);
  addEventListener('load', queueFit);
  addEventListener('resize', queueFit);
  d.addEventListener('click', queueFit, true);
  if (window.MutationObserver) {
    new MutationObserver(function (records) {
      for (var i = 0; i < records.length; i++) {
        if (records[i].addedNodes && records[i].addedNodes.length) {
          queueFit();
          break;
        }
      }
    }).observe(body, { childList: true, subtree: true });
  }
  /* Plain-text composer / reply boxes grow with their draft while focused.
     Delegated on document so it keeps working after Turbolinks swaps <body>. */
  var AREA_MAX = 220;
  function isComposerArea(el) {
    return !!el && el.tagName === 'TEXTAREA' &&
      typeof el.closest === 'function' && !!el.closest('.post-composer');
  }
  function growArea(el) {
    if (!isComposerArea(el) || d.activeElement !== el) return;
    if (el.__icityBase == null) {
      var cs = getComputedStyle(el);
      el.__icityBase = parseFloat(cs.height) || 0;
      el.__icityBorder = (parseFloat(cs.borderTopWidth) || 0) +
        (parseFloat(cs.borderBottomWidth) || 0);
      el.__icityPrevHeight = el.style.height;
      el.__icityPrevOverflow = el.style.overflowY;
    }
    var base = el.__icityBase;
    var top = el.scrollTop;
    el.style.height = base + 'px';
    var need = el.scrollHeight + el.__icityBorder;
    var max = Math.max(base, AREA_MAX);
    var h = Math.min(Math.max(base, need), max);
    el.style.height = h + 'px';
    el.style.overflowY = need > h ? 'auto' : 'hidden';
    el.scrollTop = top;
  }
  function resetArea(el) {
    if (!isComposerArea(el) || el.__icityBase == null) return;
    el.style.height = el.__icityPrevHeight || '';
    el.style.overflowY = el.__icityPrevOverflow || '';
    el.__icityBase = null;
  }
  d.addEventListener('focusin', function (e) { growArea(e.target); });
  d.addEventListener('input', function (e) { growArea(e.target); });
  d.addEventListener('focusout', function (e) { resetArea(e.target); });
})();
/* Site photo previews are built from FileReader.readAsDataURL -> <img src="data:...">.
   Android WebView refuses data: URLs beyond ~1-2 MB, so larger photos show a broken
   image icon in the composer (the upload itself still works). Once the site appends
   a preview, re-point it at a blob: URL of the same File, which has no length limit.
   The site keeps the original File in jQuery data on the <img> and uploads that, so
   neither the picked file nor the upload request changes. */
(function () {
  var d = document;
  function photoFile(img) {
    try {
      if (window.jQuery) return window.jQuery(img).data('file') || null;
    } catch (e) {}
    return null;
  }
  function fixPhoto(img) {
    if (!img || img.tagName !== 'IMG') return;
    var src = img.getAttribute('src') || '';
    if (src.slice(0, 5) !== 'data:') return;
    var file = photoFile(img);
    if (!file || typeof URL === 'undefined' || !URL.createObjectURL) return;
    try {
      img.src = URL.createObjectURL(file);
    } catch (e) {}
  }
  function scan(node) {
    if (!node || node.nodeType !== 1) return;
    if (node.tagName === 'IMG') {
      if (node.closest && node.closest('.photos-queue')) fixPhoto(node);
      return;
    }
    if (!node.querySelectorAll) return;
    var imgs = node.querySelectorAll('img');
    for (var i = 0; i < imgs.length; i++) {
      if (imgs[i].closest && imgs[i].closest('.photos-queue')) fixPhoto(imgs[i]);
    }
  }
  if (window.MutationObserver) {
    new MutationObserver(function (records) {
      for (var i = 0; i < records.length; i++) {
        var added = records[i].addedNodes;
        for (var j = 0; j < added.length; j++) scan(added[j]);
      }
    }).observe(d.body, { childList: true, subtree: true });
  }
})();

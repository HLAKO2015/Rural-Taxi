// Shared by every page: icon, install info, demo banner, privacy link and a small "tap" vibration on buttons.
// Set DEMO to false once you are on a paid plan with a disk (data no longer resets).
(function () {
  var DEMO = true;

  function addLink(rel, href, extra) {
    var l = document.createElement('link');
    l.rel = rel; l.href = href;
    Object.keys(extra || {}).forEach(function (k) { l.setAttribute(k, extra[k]); });
    document.head.appendChild(l);
  }

  document.addEventListener('DOMContentLoaded', function () {
    addLink('icon', '/logo.svg', { type: 'image/svg+xml' });
    addLink('apple-touch-icon', '/icon-192.png');
    addLink('manifest', '/manifest.webmanifest');
    if (!document.querySelector('meta[name=theme-color]')) {
      var m = document.createElement('meta');
      m.name = 'theme-color'; m.content = '#16171b';
      document.head.appendChild(m);
    }
    if (DEMO) {
      var b = document.createElement('div');
      b.className = 'demo';
      b.textContent = 'Demo version: accounts and requests may be reset at any time.';
      document.body.insertBefore(b, document.body.firstChild);
    }
    var f = document.createElement('p'), a = document.createElement('a');
    f.className = 'foot'; a.href = '/privacy'; a.textContent = 'Privacy notice';
    f.appendChild(a); document.body.appendChild(f);
  });

  // a short buzz when a key is pressed (phones that support it; ignored elsewhere)
  document.addEventListener('click', function (e) {
    var t = e.target.closest ? e.target.closest('button, .btn') : null;
    if (t && !t.disabled && navigator.vibrate) navigator.vibrate(12);
  });
})();
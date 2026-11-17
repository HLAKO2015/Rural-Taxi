// Shared by every page: demo banner, privacy link, browser colour.
// Set DEMO to false once you are on a paid plan with a disk (data no longer resets).
(function () {
  var DEMO = true;
  document.addEventListener('DOMContentLoaded', function () {
    if (!document.querySelector('meta[name=theme-color]')) {
      var m = document.createElement('meta');
      m.name = 'theme-color'; m.content = '#f5b800';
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
})();
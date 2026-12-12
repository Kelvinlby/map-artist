// Sets the color theme before the page paints, so there is no flash: "light", "dark", or "system" (the default).
(function () {
  var choice = 'system';
  try { choice = localStorage.getItem('theme') || 'system'; } catch (e) {}
  var dark = choice === 'dark' || (choice === 'system' && matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
})();

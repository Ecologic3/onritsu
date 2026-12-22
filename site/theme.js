// Loaded in <head> before the first paint: saved theme, matching browser color, and the js flag.
(() => {
  const root = document.documentElement;
  root.classList.add('js');

  try {
    const saved = JSON.parse(localStorage.getItem('onritsu.site.v1'))?.theme;
    if (saved === 'light' || saved === 'dark') root.dataset.theme = saved;
  } catch {
    // ignore storage errors
  }

  const meta = document.querySelector('meta[name="theme-color"]');
  const syncThemeColor = () => {
    const bg = getComputedStyle(root).getPropertyValue('--bg').trim();
    if (meta && bg) meta.content = bg;
  };
  syncThemeColor();
  new MutationObserver(syncThemeColor).observe(root, { attributeFilter: ['data-theme'] });
})();

// Loaded in <head> before the first paint. From then on lib/appearance.svelte.ts takes care of it.
(() => {
  let theme = null;
  try {
    theme = localStorage.getItem('onritsu.theme');
  } catch {
    // ignore
  }
  if (theme !== 'dark' && theme !== 'light') {
    theme = window.matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
  }
  document.documentElement.dataset.theme = theme;
})();

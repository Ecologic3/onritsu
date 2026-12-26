/// <reference types="vite/client" />
import { mount } from 'svelte';
import './app.css';
import App from './App.svelte';
import { isUploading } from './lib/api';
import { player } from './lib/player.svelte';

const app = mount(App, {
  target: document.getElementById('app')!,
});

if ('serviceWorker' in navigator && import.meta.env.PROD) {
  const UPDATE_CHECK_MS = 60 * 60 * 1000;
  let checkedAt = Date.now();
  let outdated = false;

  // The new version drops the old cache, so a missing own script means this page is older.
  navigator.serviceWorker.addEventListener('controllerchange', () => {
    void caches
      .match(new URL(import.meta.url).pathname)
      .then((own) => {
        outdated = !own;
        if (!outdated) return;
        reload();
        // Nothing tells when an upload in the background is done.
        window.setInterval(reload, 60_000);
      })
      .catch(() => {});
  });

  function busy(): boolean {
    return (
      player.playing ||
      isUploading() ||
      document.querySelector('[aria-modal="true"]') !== null ||
      document.activeElement instanceof HTMLInputElement ||
      document.activeElement instanceof HTMLTextAreaElement
    );
  }

  function reload() {
    if (outdated && document.hidden && !busy()) window.location.reload();
  }

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      reload();
    } else if (Date.now() - checkedAt > UPDATE_CHECK_MS) {
      checkedAt = Date.now();
      void navigator.serviceWorker
        .getRegistration()
        .then((reg) => reg?.update())
        .catch(() => {});
    }
  });

  window.addEventListener('load', () => {
    void navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' }).catch(() => {});
  });
}

export default app;

import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { defineConfig } from 'vitest/config';
import type { Plugin } from 'vite';
import { svelte } from '@sveltejs/vite-plugin-svelte';

const SHELL_FILES = ['index.html', 'theme.js', 'manifest.webmanifest', 'icon.svg', 'icon-192.png', 'icon-512.png'];

// Writes the build id and asset list into sw.js, so every build gets its own cache.
function serviceWorkerBuild(): Plugin {
  return {
    name: 'onritsu-sw',
    apply: 'build',
    writeBundle(options, bundle) {
      const dir = options.dir!;
      const assets = Object.keys(bundle)
        .filter((file) => file.startsWith('assets/'))
        .sort();
      const hash = createHash('sha256');
      for (const file of [...SHELL_FILES, ...assets]) hash.update(readFileSync(join(dir, file)));
      const sw = join(dir, 'sw.js');
      writeFileSync(
        sw,
        readFileSync(sw, 'utf8')
          .replace('__BUILD__', hash.digest('hex').slice(0, 12))
          .replace("'__ASSETS__'", assets.map((file) => `'/${file}'`).join(', ')),
      );
    },
  };
}

export default defineConfig({
  plugins: [svelte(), serviceWorkerBuild()],
  // Without this, tests load the server build of Svelte, where state is not reactive.
  resolve: process.env.VITEST ? { conditions: ['browser'] } : undefined,
  // A sample for the tests.
  assetsInclude: ['**/*.zip'],
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://127.0.0.1:8080',
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
  test: {
    include: ['src/**/*.test.ts'],
  },
});

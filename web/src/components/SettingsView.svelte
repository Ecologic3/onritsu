<script lang="ts">
  import { api, type StreamQuality } from '../lib/api';
  import { appearance, type ThemeChoice } from '../lib/appearance.svelte';
  import { keep } from '../lib/keep.svelte';
  import { library, ROLES } from '../lib/library.svelte';
  import { nav } from '../lib/nav.svelte';
  import { player } from '../lib/player.svelte';
  import type { SettingsPage } from '../lib/route';
  import { ui } from '../lib/ui.svelte';
  import SwitchRow from './SwitchRow.svelte';

  interface Props {
    onPassword: () => void;
    onShortcuts: () => void;
    onSignOut: () => void;
  }

  let { onPassword, onShortcuts, onSignOut }: Props = $props();

  const THEMES: Record<ThemeChoice, string> = { system: 'System', dark: 'Dark', light: 'Light' };
  const QUALITIES: Record<StreamQuality, string> = {
    original: 'Original',
    high: '192k Opus',
    medium: '128k Opus',
    low: '64k Opus',
  };
  const CROSSFADES = [0, 1, 2, 3, 4, 5, 6, 8, 10, 12];

  let version = $state('');
  let address = $state<string | null>(null);
  void api
    .status()
    .then((res) => {
      version = `v${res.version}`;
      address = res.address ?? null;
    })
    .catch(() => {});

  function seconds(secs: number): string {
    return secs === 0 ? 'Off' : `${secs} s`;
  }

  function choose<T extends string | number>(
    at: Element,
    title: string,
    options: Array<[T, string]>,
    current: T,
    set: (value: T) => void,
  ) {
    ui.openMenu(at, title, () =>
      options.map(([value, label]) => ({ label, active: value === current, run: () => set(value) })),
    );
  }
</script>

{#snippet row(label: string, value: string, open: (at: Element) => void, menu = false)}
  <button class="entry" aria-haspopup={menu ? 'menu' : undefined} onclick={(e) => open(e.currentTarget)}>
    <span class="grow">{label}</span><span class="value cut num">{value}</span>
  </button>
{/snippet}

{#snippet link(label: string, value: string, settings: SettingsPage)}
  {@render row(label, value, () => nav.go({ tab: 'settings', settings }))}
{/snippet}

<h2 class="heading">Appearance</h2>
{@render row(
  'Theme',
  THEMES[appearance.choice],
  (at) =>
    choose(at, 'Theme', Object.entries(THEMES) as Array<[ThemeChoice, string]>, appearance.choice, (t) =>
      appearance.choose(t),
    ),
  true,
)}

<h2 class="heading">Playback</h2>
{@render row(
  'Stream quality',
  QUALITIES[player.streamQuality],
  (at) =>
    choose(
      at,
      'Stream quality',
      Object.entries(QUALITIES) as Array<[StreamQuality, string]>,
      player.streamQuality,
      (q) => player.setStreamQuality(q),
    ),
  true,
)}
{@render row(
  'Crossfade',
  seconds(player.crossfadeSecs),
  (at) =>
    choose(
      at,
      'Crossfade',
      CROSSFADES.map((secs) => [secs, seconds(secs)]),
      player.crossfadeSecs,
      (secs) => player.setCrossfade(secs),
    ),
  true,
)}
<SwitchRow label="Even volume" checked={player.evenVolume} onChange={(on) => player.setEvenVolume(on)} />
<SwitchRow
  label="Online lyrics (LRCLIB)"
  checked={player.allowLrclib}
  onChange={(on) => player.setAllowLrclib(on)}
/>

<h2 class="heading">Server</h2>
{#if keep.isPossible}
  <SwitchRow
    label="Keep all songs on this device"
    checked={keep.isOn}
    value={keep.progress ? `${keep.progress.done} / ${keep.progress.total}` : undefined}
    onChange={(on) => void keep.set(on)}
  />
  {#if keep.knowsMobileData}
    <SwitchRow
      label="Sync songs over mobile data"
      checked={keep.onMobileData}
      disabled={!keep.isOn}
      onChange={(on) => void keep.setMobileData(on)}
    />
  {/if}
{/if}
{@render link('Libraries', library.loaded ? String(library.libraries.length) : '', 'libraries')}
{#if address}
  <div class="entry"><span class="grow">Address in your network</span><span class="value cut">{address}</span></div>
{/if}
{@render link('Server status', version, 'status')}

<h2 class="heading">Users and access</h2>
{#if library.isAdmin}
  {@render link('Users', '', 'users')}
  {@render link('Invites', '', 'invites')}
{/if}
{@render link('API keys', '', 'keys')}

<h2 class="heading">Account</h2>
<div class="entry">
  <span class="grow">Signed in as</span>
  <span class="value cut">{library.user && `${library.user.username} (${ROLES[library.user.role]})`}</span>
</div>
{@render row('Password', '', onPassword)}
{@render row('Sign out', '', onSignOut)}

<h2 class="heading">Keyboard</h2>
{@render row('Keyboard shortcuts', '?', onShortcuts)}

<h2 class="heading">App</h2>
<a class="entry" href="https://onritsu.app/privacy" target="_blank" rel="noreferrer">Privacy policy</a>
<div class="end"></div>

<style>
  .end {
    height: 24px;
  }
</style>

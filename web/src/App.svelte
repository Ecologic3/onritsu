<script lang="ts">
  import { onMount } from 'svelte';

  interface HealthResponse {
    status: string;
    name: string;
    version: string;
    setup_required: boolean;
    track_count: number;
  }

  let health = $state<HealthResponse | null>(null);
  let error = $state<string | null>(null);

  onMount(async () => {
    try {
      const res = await fetch('/api/v1/health');
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      health = (await res.json()) as HealthResponse;
    } catch (err) {
      error = err instanceof Error ? err.message : 'Unable to reach Onritsu server';
    }
  });
</script>

<div class="shell">
  <aside class="sidebar">
    <div class="brand">
      <img src="/icon.svg" alt="Onritsu" class="logo" />
      <div>
        <div class="brand-name">Onritsu</div>
        <div class="brand-sub">音律</div>
      </div>
    </div>

    <nav class="nav">
      <button class="nav-item active" type="button">Home</button>
      <button class="nav-item" type="button" disabled>Songs</button>
      <button class="nav-item" type="button" disabled>Artists</button>
      <button class="nav-item" type="button" disabled>Albums</button>
      <button class="nav-item" type="button" disabled>Folders</button>
      <button class="nav-item" type="button" disabled>Playlists</button>
      <button class="nav-item" type="button" disabled>Stats</button>
    </nav>
  </aside>

  <main class="main">
    <section class="hero">
      <h1>Onritsu Server Online</h1>
      <p class="lead">
        Foundation slice running. Dark-first precision UI embedded straight into the Rust binary.
      </p>

      {#if error}
        <div class="card error">Server check failed: {error}</div>
      {:else if health}
        <div class="grid">
          <div class="card">
            <span class="label">Status</span>
            <strong class="value ok">{health.status}</strong>
          </div>
          <div class="card">
            <span class="label">Version</span>
            <strong class="value">{health.version}</strong>
          </div>
          <div class="card">
            <span class="label">Tracks Indexed</span>
            <strong class="value">{health.track_count}</strong>
          </div>
          <div class="card">
            <span class="label">Setup</span>
            <strong class="value">{health.setup_required ? 'Owner setup pending' : 'Ready'}</strong>
          </div>
        </div>
      {:else}
        <div class="card">Connecting to Onritsu server...</div>
      {/if}
    </section>
  </main>
</div>

<style>
  .shell {
    display: grid;
    grid-template-columns: 232px 1fr;
    min-height: 100vh;
  }

  .sidebar {
    background: var(--bg-elevated);
    border-right: 1px solid var(--border);
    padding: 20px 14px;
    display: flex;
    flex-direction: column;
    gap: 24px;
  }

  .brand {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 4px 8px;
  }

  .logo {
    width: 36px;
    height: 36px;
    border-radius: 10px;
  }

  .brand-name {
    font-size: 1.05rem;
    font-weight: 700;
    letter-spacing: -0.02em;
  }

  .brand-sub {
    font-size: 0.75rem;
    color: var(--text-muted);
  }

  .nav {
    display: flex;
    flex-direction: column;
    gap: 4px;
  }

  .nav-item {
    all: unset;
    cursor: pointer;
    padding: 10px 12px;
    border-radius: 8px;
    font-size: 0.92rem;
    color: var(--text-muted);
    transition: background 120ms ease, color 120ms ease;
  }

  .nav-item:hover:not(:disabled) {
    background: var(--bg-hover);
    color: var(--text);
  }

  .nav-item.active {
    background: var(--accent-soft);
    color: var(--accent);
    font-weight: 600;
  }

  .nav-item:disabled {
    opacity: 0.45;
    cursor: default;
  }

  .main {
    padding: 36px 40px;
    background: radial-gradient(circle at top right, var(--accent-soft), transparent 42%), var(--bg);
  }

  .hero {
    max-width: 780px;
  }

  h1 {
    margin: 0 0 8px;
    font-size: 1.85rem;
    letter-spacing: -0.03em;
  }

  .lead {
    margin: 0 0 28px;
    color: var(--text-muted);
    line-height: 1.5;
  }

  .grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
    gap: 14px;
  }

  .card {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 16px 18px;
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .card.error {
    border-color: rgba(248, 113, 113, 0.45);
    color: #fca5a5;
  }

  .label {
    font-size: 0.78rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--text-muted);
  }

  .value {
    font-size: 1.15rem;
    font-family: var(--font-mono);
  }

  .value.ok {
    color: var(--accent);
  }

  @media (max-width: 720px) {
    .shell {
      grid-template-columns: 1fr;
    }
    .sidebar {
      border-right: none;
      border-bottom: 1px solid var(--border);
    }
    .nav {
      flex-direction: row;
      overflow-x: auto;
    }
    .main {
      padding: 24px 20px;
    }
  }
</style>

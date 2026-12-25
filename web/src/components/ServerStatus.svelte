<script lang="ts">
  import { api, type ServerStatus } from '../lib/api';
  import { formatSize } from '../lib/songs';
  import LoadError from './LoadError.svelte';

  let status = $state.raw<ServerStatus | null>(null);
  let error = $state<unknown>(null);

  async function load() {
    error = null;
    try {
      status = await api.status();
    } catch (err) {
      error = err;
    }
  }

  void load();
</script>

{#snippet row(label: string, value: string)}
  <div class="entry"><span class="grow">{label}</span><span class="value num">{value}</span></div>
{/snippet}

{#if error}
  <LoadError {error} onRetry={() => void load()} />
{:else if status}
  {@render row('Version', `v${status.version}`)}
  {#if status.update}{@render row('New version', `v${status.update}`)}{/if}
  {@render row('Database version', String(status.schema_version))}
  {@render row('Songs', String(status.total_tracks))}
  {@render row('Loudness', `${status.analyzed_loudness} / ${status.total_tracks}`)}
  {@render row('Waveforms', `${status.analyzed_waveform} / ${status.total_tracks}`)}
  {@render row(
    'Transcode cache',
    `${formatSize(status.transcode_cache_bytes)} / ${formatSize(status.transcode_cache_max_bytes)}`,
  )}
  <button class="entry" onclick={() => void load()}><span class="text-btn plain">Refresh</span></button>
{/if}

<style>
  .plain {
    min-height: 0;
    padding: 0;
  }
</style>

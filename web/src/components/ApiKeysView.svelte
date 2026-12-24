<script lang="ts">
  import { api, type ApiKeyInfo, type ApiKeyScope } from '../lib/api';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';
  import Icon from './Icon.svelte';
  import LoadError from './LoadError.svelte';
  import SecretDialog from './SecretDialog.svelte';

  const SCOPES: Record<ApiKeyScope, string> = { now_playing: 'Now playing', subsonic: 'Subsonic apps', full: 'Full access' };

  let keys = $state.raw<ApiKeyInfo[]>([]);
  let loadError = $state<unknown>(null);
  let adding = $state(false);
  let label = $state('');
  let scope = $state<ApiKeyScope>('now_playing');
  let busy = $state(false);
  let error = $state<string | null>(null);
  let token = $state<string | null>(null);

  async function load() {
    loadError = null;
    try {
      keys = (await api.listApiKeys()).api_keys;
    } catch (err) {
      loadError = err;
    }
  }

  async function create() {
    if (busy || !label.trim()) return;
    busy = true;
    error = null;
    try {
      token = (await api.createApiKey(label.trim(), scope)).token;
      label = '';
      adding = false;
      await load();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating the key';
    } finally {
      busy = false;
    }
  }

  async function revoke(key: ApiKeyInfo) {
    if (!(await ui.confirm(`Delete the key "${key.label}"?`, 'Delete'))) return;
    try {
      await api.revokeApiKey(key.id);
      await load();
    } catch (err) {
      ui.fail(err, 'API key not deleted');
    }
  }

  function openScopes(at: Element) {
    ui.openMenu(at, 'Access', () =>
      (['now_playing', 'subsonic', 'full'] as const).map((value) => ({
        label: SCOPES[value],
        active: scope === value,
        run: () => { scope = value; },
      })),
    );
  }

  void load();
</script>

{#if loadError}
  <LoadError error={loadError} onRetry={() => void load()} />
{:else}
  {#each keys as key (key.id)}
    <div class="entry key">
      <span class="grow"><span class="cut">{key.label}</span><span class="sub">{SCOPES[key.scope ?? 'full']}</span></span>
      <button class="icon-btn" aria-label="Delete" onclick={() => void revoke(key)}><Icon name="close" /></button>
    </div>
  {:else}
    <div class="empty">No API keys</div>
  {/each}
  <button class="entry" onclick={() => { error = null; scope = 'now_playing'; adding = true; }}><span class="add">New API key</span></button>
{/if}

{#if adding}
  <Dialog title="New API key" onClose={() => { adding = false; }} onSubmit={() => void create()}>
    {#if error}<div class="fail" role="alert">{error}</div>{/if}
    <label class="field">Name<input type="text" bind:value={label} autocomplete="off" required /></label>
    <div class="flat">
      <button type="button" class="entry" aria-haspopup="menu" onclick={(e) => openScopes(e.currentTarget)}>
        <span class="grow">Access</span><span class="value">{SCOPES[scope]}</span>
      </button>
    </div>
    {#snippet actions()}
      <button type="button" class="text-btn quiet" onclick={() => { adding = false; }}>Cancel</button>
      <button type="submit" class="text-btn" disabled={busy || !label.trim()}>Create</button>
    {/snippet}
  </Dialog>
{/if}

{#if token}
  <SecretDialog title="API key" secret={token} onClose={() => { token = null; }} />
{/if}

<style>
  .key {
    padding-inline-end: 4px;
  }
  .key .cut {
    display: block;
  }
  .add {
    color: var(--accent);
    font-weight: 500;
  }
  .flat {
    --inset: 0px;
  }
</style>

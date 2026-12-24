<script lang="ts">
  import { api, type InviteInfo } from '../lib/api';
  import { formatDate } from '../lib/format';
  import { ROLES } from '../lib/library.svelte';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';
  import Icon from './Icon.svelte';
  import LoadError from './LoadError.svelte';
  import SecretDialog from './SecretDialog.svelte';

  let invites = $state.raw<InviteInfo[]>([]);
  let loadError = $state<unknown>(null);
  let adding = $state(false);
  let role = $state<'member' | 'admin'>('member');
  let maxUses = $state(1);
  let hours = $state(72);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let link = $state<string | null>(null);

  async function load() {
    loadError = null;
    try {
      invites = (await api.listInvites()).invites;
    } catch (err) {
      loadError = err;
    }
  }

  function details(invite: InviteInfo): string {
    const used = `${invite.uses} of ${invite.max_uses} used`;
    if (!invite.expires_at) return used;
    return `${used} / until ${formatDate(invite.expires_at * 1000, true)}`;
  }

  async function create() {
    if (busy) return;
    busy = true;
    error = null;
    try {
      const res = await api.createInvite(role, maxUses, hours);
      link = `${window.location.origin}/?invite=${encodeURIComponent(res.code)}`;
      adding = false;
      await load();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating the invite';
    } finally {
      busy = false;
    }
  }

  async function remove(id: string) {
    try {
      await api.deleteInvite(id);
      await load();
    } catch (err) {
      ui.fail(err, 'Invite not deleted');
    }
  }

  function openRoles(at: Element) {
    ui.openMenu(at, 'Role', () =>
      (['member', 'admin'] as const).map((value) => ({
        label: ROLES[value],
        active: role === value,
        run: () => { role = value; },
      })),
    );
  }

  void load();
</script>

{#if loadError}
  <LoadError error={loadError} onRetry={() => void load()} />
{:else}
  {#each invites as invite (invite.id)}
    <div class="entry invite">
      <span class="grow">{ROLES[invite.role]}<span class="sub num">{details(invite)}</span></span>
      <button class="icon-btn" aria-label="Delete" onclick={() => void remove(invite.id)}><Icon name="close" /></button>
    </div>
  {:else}
    <div class="empty">No invites</div>
  {/each}
  <button class="entry" onclick={() => { error = null; adding = true; }}><span class="add">New invite</span></button>
{/if}

{#if adding}
  <Dialog title="New invite" onClose={() => { adding = false; }} onSubmit={() => void create()}>
    {#if error}<div class="fail" role="alert">{error}</div>{/if}
    <div class="flat">
      <button type="button" class="entry" aria-haspopup="menu" onclick={(e) => openRoles(e.currentTarget)}>
        <span class="grow">Role</span><span class="value">{ROLES[role]}</span>
      </button>
    </div>
    <label class="field">Uses<input type="number" min="1" max="100" bind:value={maxUses} required /></label>
    <label class="field">Valid for (hours)<input type="number" min="1" max="8760" bind:value={hours} required /></label>
    {#snippet actions()}
      <button type="button" class="text-btn quiet" onclick={() => { adding = false; }}>Cancel</button>
      <button type="submit" class="text-btn" disabled={busy || !maxUses || !hours}>Create</button>
    {/snippet}
  </Dialog>
{/if}

{#if link}
  <SecretDialog title="Invite link" secret={link} onClose={() => { link = null; }} />
{/if}

<style>
  .invite {
    padding-inline-end: 4px;
  }
  .add {
    color: var(--accent);
    font-weight: 500;
  }
  .flat {
    --inset: 0px;
  }
</style>

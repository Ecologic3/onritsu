<script lang="ts">
  import { api, type LibraryMember, type LibraryRecord } from '../lib/api';
  import { library } from '../lib/library.svelte';
  import { countOf } from '../lib/songs';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';
  import Icon from './Icon.svelte';
  import SwitchRow from './SwitchRow.svelte';

  let adding = $state(false);
  let name = $state('');
  let path = $state('');
  let shared = $state(library.isAdmin);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let scanning = $state<string | null>(null);

  let sharing = $state.raw<LibraryRecord | null>(null);
  let members = $state.raw<LibraryMember[]>([]);
  let username = $state('');
  let permission = $state<'read' | 'write'>('read');

  const PERMISSIONS = { read: 'Read only', write: 'Read and write' };

  async function refresh() {
    await Promise.all([library.loadLibraries(), library.loadPlaylists()]).catch((err: unknown) =>
      ui.fail(err, 'Libraries not loaded'),
    );
  }

  function details(lib: LibraryRecord): string {
    return [
      countOf(lib.track_count, 'song'),
      lib.is_shared ? 'Shared' : 'Private',
      lib.available ? '' : 'Unavailable',
    ]
      .filter(Boolean)
      .join(' / ');
  }

  async function add() {
    if (busy || !name.trim() || !path.trim()) return;
    busy = true;
    error = null;
    try {
      const res = await api.createLibrary(name.trim(), path.trim(), shared);
      adding = false;
      name = '';
      path = '';
      const errors = res.scan.errors ? `, ${countOf(res.scan.errors, 'error')}` : '';
      ui.say(`Added ${countOf(res.scan.added, 'song')}${errors}`);
      await refresh();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed adding the library';
    } finally {
      busy = false;
    }
  }

  async function rescan(lib: LibraryRecord) {
    scanning = lib.id;
    try {
      const rep = await api.scanLibrary(lib.id);
      const parts = [`${rep.added} added`, `${rep.updated} updated`, `${rep.removed} removed`];
      if (rep.moved) parts.push(`${rep.moved} moved`);
      if (rep.restored) parts.push(`${rep.restored} restored`);
      if (rep.errors) parts.push(countOf(rep.errors, 'error'));
      ui.say(parts.join(', '));
    } catch (err) {
      ui.fail(err, 'Scan failed');
    } finally {
      scanning = null;
    }
    await refresh();
  }

  async function remove(lib: LibraryRecord) {
    if (!(await ui.confirm(`Remove "${lib.name}"?`, 'Remove'))) return;
    try {
      await api.deleteLibrary(lib.id);
      await refresh();
    } catch (err) {
      ui.fail(err, 'Library not removed');
    }
  }

  async function openMembers(lib: LibraryRecord) {
    sharing = lib;
    username = '';
    // Everyone can read a shared library, so only write access can be granted there.
    permission = lib.is_shared ? 'write' : 'read';
    error = null;
    members = [];
    try {
      const res = await api.listLibraryMembers(lib.id);
      if (sharing?.id === lib.id) members = res.members;
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed loading members';
    }
  }

  async function grant() {
    const lib = sharing;
    if (!lib || !username.trim()) return;
    error = null;
    try {
      const { member } = await api.upsertLibraryMember(lib.id, username.trim(), permission);
      if (sharing?.id !== lib.id) return;
      username = '';
      members = [...members.filter((m) => m.user_id !== member.user_id), member];
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed adding the member';
    }
  }

  async function revoke(userId: string) {
    const lib = sharing;
    if (!lib) return;
    error = null;
    try {
      await api.removeLibraryMember(lib.id, userId);
      if (sharing?.id === lib.id) members = members.filter((m) => m.user_id !== userId);
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed removing the member';
    }
  }

  function openPermissions(at: Element) {
    const choices = sharing?.is_shared ? (['write'] as const) : (['read', 'write'] as const);
    ui.openMenu(at, 'Access', () =>
      choices.map((value) => ({
        label: PERMISSIONS[value],
        active: permission === value,
        run: () => { permission = value; },
      })),
    );
  }

  function openMenu(at: Element, lib: LibraryRecord) {
    ui.openMenu(at, lib.name, () => [
      lib.can_write && { icon: 'recent', label: 'Rescan', disabled: scanning !== null, run: () => void rescan(lib) },
      lib.can_manage && { icon: 'artist', label: 'Members', run: () => void openMembers(lib) },
      lib.can_manage && { icon: 'remove', label: 'Remove', danger: true, run: () => void remove(lib) },
    ]);
  }
</script>

{#each library.libraries as lib (lib.id)}
  <div class="entry library">
    <span class="grow">
      <span class="cut">{lib.name}</span>
      {#if lib.root_path}<span class="sub cut">{lib.root_path}</span>{/if}
      <span class={['sub num', { fail: !lib.available }]}>{scanning === lib.id ? 'Scanning' : details(lib)}</span>
    </span>
    {#if lib.can_write || lib.can_manage}
      <button class="icon-btn" aria-label="More" aria-haspopup="menu" onclick={(e) => openMenu(e.currentTarget, lib)}>
        <Icon name="more" />
      </button>
    {/if}
  </div>
{:else}
  <div class="empty">No libraries</div>
{/each}
{#if library.isAdmin}
  <button class="entry" onclick={() => { error = null; adding = true; }}><span class="add">Add library</span></button>
{/if}

{#if adding}
  <Dialog title="Add library" onClose={() => { adding = false; }} onSubmit={() => void add()}>
    {#if error}<div class="fail" role="alert">{error}</div>{/if}
    <label class="field">Name<input type="text" bind:value={name} autocomplete="off" required /></label>
    <label class="field">Folder path<input type="text" bind:value={path} autocomplete="off" required /></label>
    <div class="flat"><SwitchRow label="Shared" checked={shared} onChange={(on) => { shared = on; }} /></div>
    {#snippet actions()}
      <button type="button" class="text-btn quiet" onclick={() => { adding = false; }}>Cancel</button>
      <button type="submit" class="text-btn" disabled={busy || !name.trim() || !path.trim()}>
        {busy ? 'Scanning' : 'Add'}
      </button>
    {/snippet}
  </Dialog>
{/if}

{#if sharing}
  <Dialog title={`Members of "${sharing.name}"`} onClose={() => { sharing = null; }} onSubmit={() => void grant()}>
    {#if error}<div class="fail" role="alert">{error}</div>{/if}
    <div class="flat">
      {#each members as member (member.user_id)}
        <div class="entry">
          <span class="grow cut">{member.username}</span>
          <span class="value">{PERMISSIONS[member.permission]}</span>
          <button type="button" class="icon-btn" aria-label={`Remove ${member.username}`} onclick={() => void revoke(member.user_id)}>
            <Icon name="close" />
          </button>
        </div>
      {:else}
        <div class="entry"><span class="value">No members</span></div>
      {/each}
    </div>
    <label class="field">Username<input type="text" bind:value={username} autocomplete="off" required /></label>
    <div class="flat">
      <button type="button" class="entry" aria-haspopup="menu" onclick={(e) => openPermissions(e.currentTarget)}>
        <span class="grow">Access</span><span class="value">{PERMISSIONS[permission]}</span>
      </button>
    </div>
    {#snippet actions()}
      <button type="button" class="text-btn quiet" onclick={() => { sharing = null; }}>Close</button>
      <button type="submit" class="text-btn" disabled={!username.trim()}>Add</button>
    {/snippet}
  </Dialog>
{/if}

<style>
  .library {
    min-height: 68px;
    padding-inline-end: 4px;
  }
  .library .cut {
    display: block;
  }
  .library .fail {
    color: var(--danger);
  }
  .add {
    color: var(--accent);
    font-weight: 500;
  }
  .flat {
    --inset: 0px;
  }
</style>

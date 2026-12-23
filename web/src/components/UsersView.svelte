<script lang="ts">
  import { api, type UserSummary } from '../lib/api';
  import { library } from '../lib/library.svelte';
  import { ui } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';
  import LoadError from './LoadError.svelte';

  let users = $state.raw<UserSummary[]>([]);
  let error = $state<unknown>(null);

  async function load() {
    error = null;
    try {
      users = (await api.listUsers()).users;
    } catch (err) {
      error = err;
    }
  }

  async function change(run: () => Promise<unknown>, fallback: string) {
    try {
      await run();
      await load();
    } catch (err) {
      ui.fail(err, fallback);
    }
  }

  async function remove(user: UserSummary) {
    if (!(await ui.confirm(`Delete "${user.username}" with all playlists and plays?`, 'Delete'))) return;
    await change(() => api.deleteAdminUser(user.id), 'Failed deleting the user');
  }

  function canChange(user: UserSummary): boolean {
    return user.role !== 'owner' && user.id !== library.user?.id;
  }

  function openMenu(at: Element, user: UserSummary) {
    const role = user.role === 'admin' ? 'member' : 'admin';
    ui.openMenu(at, user.username, () => [
      {
        icon: 'artist',
        label: role === 'admin' ? 'Make admin' : 'Make member',
        run: () => void change(() => api.patchAdminUser(user.id, { role }), 'Failed changing the role'),
      },
      {
        icon: user.disabled ? 'check' : 'never',
        label: user.disabled ? 'Enable' : 'Disable',
        run: () =>
          void change(
            () => api.patchAdminUser(user.id, { disabled: !user.disabled }),
            'Failed changing the user',
          ),
      },
      { icon: 'remove', label: 'Delete', danger: true, run: () => void remove(user) },
    ]);
  }

  void load();
</script>

{#if error}
  <LoadError {error} onRetry={() => void load()} />
{/if}
{#each users as user (user.id)}
  <div class={['entry', { menu: canChange(user) }]}>
    <span class="grow cut">{user.username}</span>
    <span class="value">{user.role}{user.disabled ? ', disabled' : ''}</span>
    {#if canChange(user)}
      <button class="icon-btn" aria-label="More" aria-haspopup="menu" onclick={(e) => openMenu(e.currentTarget, user)}>
        <Icon name="more" />
      </button>
    {/if}
  </div>
{/each}

<style>
  .menu {
    padding-inline-end: 4px;
  }
</style>

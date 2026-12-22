<script lang="ts">
  import { onMount } from 'svelte';
  import {
    api,
    type ApiKeyInfo,
    type InviteInfo,
    type UserInfo,
    type UserSummary,
  } from '../lib/api';

  interface Props {
    user: UserInfo;
    onLogout: () => void;
  }

  let { user, onLogout }: Props = $props();

  let apiKeys = $state<ApiKeyInfo[]>([]);
  let invites = $state<InviteInfo[]>([]);
  let users = $state<UserSummary[]>([]);

  let newKeyLabel = $state('');
  let createdKeyToken = $state<string | null>(null);

  let inviteRole = $state<'member' | 'admin'>('member');
  let inviteMaxUses = $state(1);
  let inviteHours = $state(72);
  let createdInviteUrl = $state<string | null>(null);
  let copyNotice = $state<string | null>(null);
  let error = $state<string | null>(null);

  const isAdmin = $derived(user.role === 'owner' || user.role === 'admin');

  async function loadAll() {
    error = null;
    try {
      const k = await api.listApiKeys();
      apiKeys = k.api_keys;
      if (isAdmin) {
        const [inv, u] = await Promise.all([api.listInvites(), api.listUsers()]);
        invites = inv.invites;
        users = u.users;
      }
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed loading account settings';
    }
  }

  async function handleCreateKey(e: Event) {
    e.preventDefault();
    if (!newKeyLabel.trim()) return;
    error = null;
    try {
      const res = await api.createApiKey(newKeyLabel.trim());
      createdKeyToken = res.token;
      newKeyLabel = '';
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating API key';
    }
  }

  async function handleRevokeKey(id: string) {
    await api.revokeApiKey(id);
    await loadAll();
  }

  async function handleCreateInvite(e: Event) {
    e.preventDefault();
    error = null;
    try {
      const res = await api.createInvite(inviteRole, inviteMaxUses, inviteHours);
      createdInviteUrl = `${window.location.origin}/?invite=${encodeURIComponent(res.code)}`;
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating invite';
    }
  }

  async function handleDeleteInvite(id: string) {
    await api.deleteInvite(id);
    await loadAll();
  }

  async function copyText(val: string, label: string) {
    try {
      if (!navigator.clipboard) throw new Error('Clipboard API unavailable');
      await navigator.clipboard.writeText(val);
      copyNotice = `${label} copied to clipboard.`;
    } catch {
      copyNotice = `Could not auto-copy ${label} (HTTPS required) - select and copy manually.`;
    }
    window.setTimeout(() => {
      copyNotice = null;
    }, 3000);
  }

  onMount(() => {
    void loadAll();
  });
</script>

<section class="settings">
  <div class="head-row">
    <div>
      <h1>Account & Settings</h1>
      <p class="muted">Signed in as <strong>{user.username}</strong> ({user.role})</p>
    </div>
    <button class="ghost-btn danger" onclick={onLogout}>Sign Out</button>
  </div>

  {#if error}
    <div class="banner err">{error}</div>
  {/if}
  {#if copyNotice}
    <div class="banner info">{copyNotice}</div>
  {/if}

  <div class="card">
    <h2>Personal API Keys</h2>
    <p class="muted">Use API keys for Discord Rich Presence helpers, scripts, or external tools.</p>
    <form class="inline-form" onsubmit={handleCreateKey}>
      <input type="text" placeholder="Key label (e.g. Laptop Discord RPC)" bind:value={newKeyLabel} required />
      <button type="submit" class="primary-btn">Create Key</button>
    </form>

    {#if createdKeyToken}
      <div class="secret-box">
        <div>Copy this key now (shown once):</div>
        <div class="secret-row">
          <code>{createdKeyToken}</code>
          <button type="button" class="ghost-btn" onclick={() => copyText(createdKeyToken!, 'API key')}>Copy</button>
        </div>
      </div>
    {/if}

    <div class="list">
      {#each apiKeys as key (key.id)}
        <div class="row">
          <div>
            <strong>{key.label}</strong>
            <div class="muted mono">id: {key.id}</div>
          </div>
          <button class="ghost-btn danger" onclick={() => handleRevokeKey(key.id)}>Revoke</button>
        </div>
      {:else}
        <div class="muted">No personal API keys yet.</div>
      {/each}
    </div>
  </div>

  {#if isAdmin}
    <div class="card">
      <h2>Invite Links (Admin)</h2>
      <p class="muted">Registration is invite-only. Generate a one-time or multi-use invite link.</p>
      <form class="invite-form" onsubmit={handleCreateInvite}>
        <select bind:value={inviteRole}>
          <option value="member">Member</option>
          <option value="admin">Admin</option>
        </select>
        <input type="number" min="1" max="100" bind:value={inviteMaxUses} title="Max uses" />
        <input type="number" min="1" max="8760" bind:value={inviteHours} title="Expires in hours" />
        <button type="submit" class="primary-btn">Generate Invite</button>
      </form>

      {#if createdInviteUrl}
        <div class="secret-box">
          <div>Shareable invite link (shown once):</div>
          <div class="secret-row">
            <code>{createdInviteUrl}</code>
            <button type="button" class="ghost-btn" onclick={() => copyText(createdInviteUrl!, 'Invite link')}>Copy</button>
          </div>
        </div>
      {/if}

      <div class="list">
        {#each invites as inv (inv.id)}
          <div class="row">
            <div>
              <strong>{inv.role}</strong> · {inv.uses}/{inv.max_uses} used
              <div class="muted mono">id: {inv.id}</div>
            </div>
            <button class="ghost-btn danger" onclick={() => handleDeleteInvite(inv.id)}>Delete</button>
          </div>
        {:else}
          <div class="muted">No active invites.</div>
        {/each}
      </div>
    </div>

    <div class="card">
      <h2>Users ({users.length})</h2>
      <div class="list">
        {#each users as u (u.id)}
          <div class="row">
            <strong>{u.username}</strong>
            <span class="pill">{u.role}</span>
          </div>
        {/each}
      </div>
    </div>
  {/if}
</section>

<style>
  .settings {
    display: flex;
    flex-direction: column;
    gap: 18px;
    max-width: 780px;
  }
  .head-row {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
  }
  h1 {
    margin: 0;
    font-size: 1.65rem;
  }
  h2 {
    margin: 0 0 6px;
    font-size: 1.05rem;
  }
  .muted {
    color: var(--text-muted);
    font-size: 0.85rem;
    margin: 0 0 12px;
  }
  .mono {
    font-family: var(--font-mono);
    font-size: 0.76rem;
  }
  .card {
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: var(--radius);
    padding: 18px;
  }
  .inline-form {
    display: grid;
    grid-template-columns: 1fr auto;
    gap: 10px;
  }
  .invite-form {
    display: grid;
    grid-template-columns: 120px 90px 100px auto;
    gap: 10px;
  }
  input,
  select {
    background: var(--bg);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 9px 11px;
    border-radius: 9px;
    font-size: 0.88rem;
  }
  .secret-box {
    margin-top: 12px;
    padding: 12px;
    border-radius: 9px;
    background: var(--accent-soft);
    border: 1px solid var(--border);
    font-size: 0.82rem;
  }
  .secret-row {
    margin-top: 6px;
    display: flex;
    align-items: center;
    gap: 10px;
  }
  .secret-row code {
    flex: 1;
    overflow-x: auto;
    font-family: var(--font-mono);
    font-size: 0.78rem;
  }
  .list {
    margin-top: 14px;
    display: flex;
    flex-direction: column;
    gap: 8px;
  }
  .row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--bg);
    border: 1px solid var(--border);
  }
  .pill {
    font-family: var(--font-mono);
    font-size: 0.75rem;
    padding: 3px 9px;
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
  }
  .primary-btn {
    border: none;
    cursor: pointer;
    background: var(--accent);
    color: #091018;
    font-weight: 700;
    padding: 9px 15px;
    border-radius: 9px;
  }
  .ghost-btn {
    border: 1px solid var(--border);
    background: transparent;
    color: var(--text);
    cursor: pointer;
    padding: 7px 12px;
    border-radius: 8px;
    font-size: 0.84rem;
  }
  .ghost-btn.danger {
    color: #fca5a5;
    border-color: rgba(248, 113, 113, 0.35);
  }
  .banner.err {
    padding: 10px 14px;
    border-radius: 9px;
    background: rgba(248, 113, 113, 0.12);
    border: 1px solid rgba(248, 113, 113, 0.35);
    color: #fca5a5;
  }
  .banner.info {
    padding: 10px 14px;
    border-radius: 9px;
    background: var(--accent-soft);
    border: 1px solid var(--border);
    font-size: 0.85rem;
  }
</style>

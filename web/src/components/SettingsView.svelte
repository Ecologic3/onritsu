<script lang="ts">
  import { onMount } from 'svelte';
  import {
    api,
    type ApiKeyInfo,
    type ApiKeyScope,
    type InviteInfo,
    type ServerStatus,
    type UserInfo,
    type UserSummary,
  } from '../lib/api';

  interface Props {
    user: UserInfo;
    theme: 'dark' | 'light';
    onThemeChange: (next: 'dark' | 'light') => void;
    onLogout: () => void;
  }

  let { user, theme, onThemeChange, onLogout }: Props = $props();

  let apiKeys = $state<ApiKeyInfo[]>([]);
  let invites = $state<InviteInfo[]>([]);
  let users = $state<UserSummary[]>([]);
  let serverStatus = $state<ServerStatus | null>(null);
  let loadSeq = 0;

  let newKeyLabel = $state('');
  let newKeyScope = $state<ApiKeyScope>('full');
  let createdKeyToken = $state<string | null>(null);

  let currentPassword = $state('');
  let newPassword = $state('');
  let confirmPassword = $state('');
  let changingPw = $state(false);

  let inviteRole = $state<'member' | 'admin'>('member');
  let inviteMaxUses = $state(1);
  let inviteHours = $state(72);
  let createdInviteUrl = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let noticeTimer: number | null = null;
  let error = $state<string | null>(null);

  const SCOPE_LABELS: Record<ApiKeyScope, string> = {
    full: 'Full access',
    now_playing: 'Now playing',
  };

  const isAdmin = $derived(user.role === 'owner' || user.role === 'admin');

  function formatMb(bytes: number): string {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
  }

  function showNotice(msg: string) {
    notice = msg;
    if (noticeTimer !== null) window.clearTimeout(noticeTimer);
    noticeTimer = window.setTimeout(() => {
      notice = null;
      noticeTimer = null;
    }, 3000);
  }

  async function loadAll() {
    const seq = ++loadSeq;
    error = null;
    try {
      const [k, st, inv, u] = await Promise.all([
        api.listApiKeys(),
        api.status(),
        isAdmin ? api.listInvites() : null,
        isAdmin ? api.listUsers() : null,
      ]);
      if (seq !== loadSeq) return;
      apiKeys = k.api_keys;
      serverStatus = st;
      invites = inv?.invites ?? [];
      users = u?.users ?? [];
    } catch (err) {
      if (seq !== loadSeq) return;
      error = err instanceof Error ? err.message : 'Failed loading account settings';
    }
  }

  async function handleChangePassword(e: Event) {
    e.preventDefault();
    if (changingPw) return;
    if (newPassword.length < 8) {
      error = 'New password must be at least 8 characters.';
      return;
    }
    if (newPassword !== confirmPassword) {
      error = 'New passwords do not match.';
      return;
    }
    changingPw = true;
    error = null;
    try {
      await api.changePassword(currentPassword, newPassword, true);
      currentPassword = '';
      newPassword = '';
      confirmPassword = '';
      showNotice('Password updated');
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed changing password';
    } finally {
      changingPw = false;
    }
  }

  async function handleToggleUserRole(u: UserSummary) {
    error = null;
    const nextRole = u.role === 'admin' ? 'member' : 'admin';
    try {
      await api.patchAdminUser(u.id, { role: nextRole });
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed updating user role';
    }
  }

  async function handleToggleUserDisabled(u: UserSummary) {
    error = null;
    try {
      await api.patchAdminUser(u.id, { disabled: !u.disabled });
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed updating user status';
    }
  }

  async function handleDeleteUser(u: UserSummary) {
    if (!window.confirm(`Permanently delete user "${u.username}" and their playlists/history?`)) {
      return;
    }
    error = null;
    try {
      await api.deleteAdminUser(u.id);
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed deleting user';
    }
  }

  async function handleCreateKey(e: Event) {
    e.preventDefault();
    if (!newKeyLabel.trim()) return;
    error = null;
    try {
      const res = await api.createApiKey(newKeyLabel.trim(), newKeyScope);
      createdKeyToken = res.token;
      newKeyLabel = '';
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed creating API key';
    }
  }

  async function handleRevokeKey(id: string) {
    error = null;
    try {
      await api.revokeApiKey(id);
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed revoking API key';
    }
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
    error = null;
    try {
      await api.deleteInvite(id);
      await loadAll();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed deleting invite';
    }
  }

  /** navigator.clipboard only exists on https and localhost. */
  function copyBySelection(val: string): boolean {
    const area = document.createElement('textarea');
    area.value = val;
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    try {
      return document.execCommand('copy');
    } catch {
      return false;
    } finally {
      area.remove();
    }
  }

  async function copyText(val: string, label: string) {
    let copied = false;
    try {
      if (navigator.clipboard) {
        await navigator.clipboard.writeText(val);
        copied = true;
      }
    } catch {
      // fall through to the selection copy
    }
    if (copied || copyBySelection(val)) {
      showNotice(`${label} copied`);
    } else {
      error = 'Copy failed';
    }
  }

  onMount(() => {
    void loadAll();
    return () => {
      if (noticeTimer !== null) window.clearTimeout(noticeTimer);
    };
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
    <div class="banner err" role="alert">{error}</div>
  {/if}
  {#if notice}
    <div class="banner info" role="status">{notice}</div>
  {/if}

  <div class="card">
    <div class="card-head">
      <h2>Theme</h2>
      <div class="row-actions">
        <button
          class={['ghost-btn', { active: theme === 'dark' }]}
          onclick={() => onThemeChange('dark')}
        >Dark</button>
        <button
          class={['ghost-btn', { active: theme === 'light' }]}
          onclick={() => onThemeChange('light')}
        >Light</button>
      </div>
    </div>
  </div>

  {#if serverStatus}
    <div class="card">
      <div class="card-head">
        <h2>Server & Analysis Status</h2>
        <button class="ghost-btn" onclick={() => void loadAll()}>Refresh</button>
      </div>
      <div class="status-grid">
        <div class="status-cell">
          <span class="muted">Loudness (EBU R128)</span>
          <strong>{serverStatus.analyzed_loudness} / {serverStatus.total_tracks}</strong>
        </div>
        <div class="status-cell">
          <span class="muted">Waveforms</span>
          <strong>{serverStatus.analyzed_waveform} / {serverStatus.total_tracks}</strong>
        </div>
        <div class="status-cell">
          <span class="muted">Transcode Cache</span>
          <strong>{formatMb(serverStatus.transcode_cache_bytes)} / {formatMb(serverStatus.transcode_cache_max_bytes)}</strong>
        </div>
        <div class="status-cell">
          <span class="muted">Server Version</span>
          <strong>v{serverStatus.version} (DB v{serverStatus.schema_version})</strong>
        </div>
      </div>
    </div>
  {/if}

  <div class="card">
    <h2>Password</h2>
    <form class="pw-form" onsubmit={handleChangePassword}>
      <input type="password" placeholder="Current password" bind:value={currentPassword} required />
      <input type="password" placeholder="New password (8+ chars)" bind:value={newPassword} minlength="8" required />
      <input type="password" placeholder="Confirm password" bind:value={confirmPassword} minlength="8" required />
      <button type="submit" class="primary-btn" disabled={changingPw}>
        {changingPw ? 'Saving...' : 'Update'}
      </button>
    </form>
  </div>

  <div class="card">
    <h2>API Keys</h2>
    <form class="key-form" onsubmit={handleCreateKey}>
      <input type="text" placeholder="Key label" bind:value={newKeyLabel} required />
      <select bind:value={newKeyScope} aria-label="Access">
        <option value="full">{SCOPE_LABELS.full}</option>
        <option value="now_playing">{SCOPE_LABELS.now_playing}</option>
      </select>
      <button type="submit" class="primary-btn">Create</button>
    </form>

    {#if createdKeyToken}
      <div class="secret-box">
        <div>Shown once:</div>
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
            <span class="pill">{SCOPE_LABELS[key.scope ?? 'full']}</span>
            <div class="muted mono">{key.id}</div>
          </div>
          <button class="ghost-btn danger" onclick={() => handleRevokeKey(key.id)}>Revoke</button>
        </div>
      {:else}
        <div class="muted">No API keys.</div>
      {/each}
    </div>
  </div>

  {#if isAdmin}
    <div class="card">
      <h2>Invites</h2>
      <form class="invite-form" onsubmit={handleCreateInvite}>
        <select bind:value={inviteRole}>
          <option value="member">Member</option>
          <option value="admin">Admin</option>
        </select>
        <input type="number" min="1" max="100" bind:value={inviteMaxUses} required title="Max uses" />
        <input type="number" min="1" max="8760" bind:value={inviteHours} required title="Expires in hours" />
        <button type="submit" class="primary-btn">Generate</button>
      </form>

      {#if createdInviteUrl}
        <div class="secret-box">
          <div>Shown once:</div>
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
            <div>
              <strong>{u.username}</strong>
              {#if u.disabled}<span class="pill warn">disabled</span>{/if}
              <span class="pill">{u.role}</span>
            </div>
            {#if u.role !== 'owner' && u.id !== user.id}
              <div class="row-actions">
                <button class="ghost-btn" onclick={() => handleToggleUserRole(u)}>
                  {u.role === 'admin' ? 'Make Member' : 'Make Admin'}
                </button>
                <button class="ghost-btn" onclick={() => handleToggleUserDisabled(u)}>
                  {u.disabled ? 'Enable' : 'Disable'}
                </button>
                <button class="ghost-btn danger" onclick={() => handleDeleteUser(u)}>Delete</button>
              </div>
            {/if}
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
  .head-row,
  .card-head {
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
  .status-grid {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
    gap: 10px;
    margin-top: 8px;
  }
  .status-cell {
    background: var(--bg);
    border: 1px solid var(--border);
    border-radius: 9px;
    padding: 10px 12px;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }
  .status-cell .muted {
    margin: 0;
    font-size: 0.74rem;
  }
  .pw-form {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
    gap: 10px;
  }
  .key-form {
    display: grid;
    grid-template-columns: 1fr auto auto;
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
    gap: 10px;
    flex-wrap: wrap;
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--bg);
    border: 1px solid var(--border);
  }
  .row-actions {
    display: flex;
    gap: 6px;
    flex-wrap: wrap;
  }
  .pill {
    font-family: var(--font-mono);
    font-size: 0.75rem;
    padding: 3px 9px;
    border-radius: 999px;
    background: var(--accent-soft);
    color: var(--accent);
    margin-left: 6px;
  }
  .pill.warn {
    background: var(--danger-bg);
    color: var(--danger);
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
  .ghost-btn.active {
    background: var(--accent-soft);
    color: var(--accent);
    border-color: var(--accent);
  }
  .ghost-btn.danger {
    color: var(--danger);
    border-color: var(--danger-border);
  }
  .banner.err {
    padding: 10px 14px;
    border-radius: 9px;
    background: var(--danger-bg);
    border: 1px solid var(--danger-border);
    color: var(--danger);
  }
  .banner.info {
    padding: 10px 14px;
    border-radius: 9px;
    background: var(--accent-soft);
    border: 1px solid var(--border);
    font-size: 0.85rem;
  }
  @media (max-width: 640px) {
    .invite-form {
      grid-template-columns: 1fr 1fr;
    }
    .key-form {
      grid-template-columns: 1fr auto;
    }
    .key-form input {
      grid-column: 1 / -1;
    }
  }
</style>

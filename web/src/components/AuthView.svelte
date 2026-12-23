<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError, api, errorLabel, type UserInfo } from '../lib/api';
  import { formatSeconds } from '../lib/format';

  interface Props {
    setupRequired: boolean;
    defaultMusicDir: string | null;
    libraryCount?: number;
    onAuthenticated: (user: UserInfo) => void;
  }

  let { setupRequired, defaultMusicDir, libraryCount = 0, onAuthenticated }: Props = $props();

  let mode = $state<'login' | 'register'>('login');
  let username = $state('');
  let password = $state('');
  let inviteCode = $state('');
  let libraryName = $state('Music');
  let libraryPath = $state('');
  let createdOwner = $state<UserInfo | null>(null);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let lockedUntil = $state(0);
  let now = $state(Date.now());

  const lockedSecs = $derived(Math.max(0, Math.ceil((lockedUntil - now) / 1000)));

  $effect(() => {
    if (!lockedUntil) return;
    const timer = window.setInterval(() => {
      now = Date.now();
      if (now >= lockedUntil) lockedUntil = 0;
    }, 500);
    return () => window.clearInterval(timer);
  });

  onMount(() => {
    if (defaultMusicDir) {
      libraryPath = defaultMusicDir;
    }
    const params = new URLSearchParams(window.location.search);
    const inv = params.get('invite');
    if (inv && !setupRequired) {
      inviteCode = inv;
      mode = 'register';
    }
  });

  async function handleSubmit(e: Event) {
    e.preventDefault();
    if (busy) return;
    busy = true;
    error = null;
    lockedUntil = 0;
    try {
      if (setupRequired) {
        const path = libraryCount === 0 ? libraryPath.trim() : '';
        if (createdOwner) {
          if (path) await api.createLibrary(libraryName.trim() || 'Music', path, true);
        } else {
          const res = await api.setup({
            username,
            password,
            library_name: path ? libraryName : undefined,
            library_path: path || undefined,
          });
          createdOwner = res.user;
          if (path && (await api.libraries()).libraries.length === 0) {
            error = 'Library folder not found';
            return;
          }
        }
        onAuthenticated(createdOwner);
      } else if (mode === 'register') {
        const res = await api.register(inviteCode, username, password);
        window.history.replaceState({}, '', '/');
        onAuthenticated(res.user);
      } else {
        const res = await api.login(username, password);
        onAuthenticated(res.user);
      }
    } catch (err) {
      if (err instanceof ApiError && err.retryAfterSecs) {
        now = Date.now();
        lockedUntil = now + err.retryAfterSecs * 1000;
      } else {
        error = err instanceof Error ? err.message : 'Authentication failed';
      }
    } finally {
      busy = false;
    }
  }
</script>

<div class="auth-wrap">
  <div class="auth-card">
    <div class="brand">
      <img src="/icon.svg" alt="Onritsu" class="logo" />
      <h1>Onritsu</h1>
    </div>

    {#if lockedSecs > 0}
      <div class="err">
        <span role="alert">{errorLabel('too_many_attempts')}.</span>
        Try again in {formatSeconds(lockedSecs)}
      </div>
    {:else if error}
      <div class="err" role="alert">{error}</div>
    {/if}

    <form onsubmit={handleSubmit} class="form">
      {#if !setupRequired && mode === 'register'}
        <label>
          <span>Invite Code</span>
          <input type="text" bind:value={inviteCode} placeholder="onr_inv_..." required />
        </label>
      {/if}

      {#if !createdOwner}
        <label>
          <span>Username</span>
          <input type="text" bind:value={username} autocomplete="username" minlength="2" required />
        </label>

        <label>
          <span>Password</span>
          <input
            type="password"
            bind:value={password}
            autocomplete={setupRequired || mode === 'register' ? 'new-password' : 'current-password'}
            minlength={setupRequired || mode === 'register' ? 8 : 1}
            required
          />
        </label>
      {/if}

      {#if setupRequired && libraryCount === 0}
        <div class="divider">Music folder (optional)</div>
        <label>
          <span>Library Name</span>
          <input type="text" bind:value={libraryName} placeholder="Music" />
        </label>
        <label>
          <span>Folder Path</span>
          <input type="text" bind:value={libraryPath} placeholder="/music" />
        </label>
      {/if}

      <button class="submit" type="submit" disabled={busy}>
        {#if busy}
          Working...
        {:else if createdOwner}
          {libraryPath.trim() ? 'Add Library' : 'Continue'}
        {:else if setupRequired}
          Create Owner Account
        {:else if mode === 'register'}
          Create Account
        {:else}
          Sign In
        {/if}
      </button>
    </form>

    {#if !setupRequired}
      <div class="toggle">
        {#if mode === 'login'}
          <button type="button" class="link-btn" onclick={() => { mode = 'register'; error = null; lockedUntil = 0; }}>
            Have an invite code? Register
          </button>
        {:else}
          <button type="button" class="link-btn" onclick={() => { mode = 'login'; error = null; lockedUntil = 0; }}>
            Already have an account? Sign in
          </button>
        {/if}
      </div>
    {/if}
  </div>
</div>

<style>
  .auth-wrap {
    min-height: 100vh;
    display: grid;
    place-items: center;
    padding: 24px;
    background: radial-gradient(circle at top center, var(--accent-soft), transparent 48%), var(--bg);
  }
  .auth-card {
    width: 100%;
    max-width: 410px;
    background: var(--bg-elevated);
    border: 1px solid var(--border);
    border-radius: 16px;
    padding: 28px;
    display: flex;
    flex-direction: column;
    gap: 18px;
  }
  .brand {
    display: flex;
    align-items: center;
    gap: 14px;
  }
  .logo {
    width: 44px;
    height: 44px;
    border-radius: 12px;
  }
  h1 {
    margin: 0;
    font-size: 1.4rem;
    letter-spacing: -0.02em;
  }
  .err {
    padding: 10px 12px;
    border-radius: 9px;
    background: var(--danger-bg);
    border: 1px solid var(--danger-border);
    color: var(--danger);
    font-size: 0.85rem;
  }
  .form {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }
  label {
    display: flex;
    flex-direction: column;
    gap: 6px;
    font-size: 0.82rem;
    color: var(--text-muted);
  }
  input {
    background: var(--bg);
    border: 1px solid var(--border);
    color: var(--text);
    padding: 10px 12px;
    border-radius: 9px;
    font-size: 0.92rem;
    outline: none;
  }
  input:focus {
    border-color: var(--accent);
  }
  .divider {
    margin-top: 6px;
    font-size: 0.76rem;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    color: var(--text-muted);
  }
  .submit {
    margin-top: 6px;
    border: none;
    cursor: pointer;
    background: var(--accent);
    color: #091018;
    font-weight: 700;
    padding: 11px 16px;
    border-radius: 10px;
    font-size: 0.94rem;
  }
  .submit:disabled {
    opacity: 0.6;
    cursor: default;
  }
  .toggle {
    text-align: center;
  }
  .link-btn {
    background: none;
    border: none;
    color: var(--accent);
    cursor: pointer;
    font-size: 0.85rem;
  }
</style>

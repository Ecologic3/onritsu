<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError, api, errorLabel, type UserInfo } from '../lib/api';
  import { formatSeconds } from '../lib/format';
  import { finishSignOut } from '../lib/signOut';
  import Icon from './Icon.svelte';

  interface Props {
    setupRequired: boolean;
    defaultMusicDir: string | null;
    libraryCount?: number;
    /** Why the last session ended, if not by signing out. */
    failure: string | null;
    onAuthenticated: (user: UserInfo) => void;
  }

  let { setupRequired, defaultMusicDir, libraryCount = 0, failure, onAuthenticated }: Props = $props();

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

  const incomplete = $derived(
    setupRequired
      ? !createdOwner && !(username.trim() && password)
      : mode === 'register' && !(inviteCode.trim() && username.trim() && password),
  );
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
      await finishSignOut();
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

<main class="scroll">
  <form onsubmit={handleSubmit}>
    <h1><Icon name="logo" />Onritsu</h1>

    {#if lockedSecs > 0}
      <div class="fail">
        <span role="alert">{errorLabel('too_many_attempts')}.</span>
        Try again in {formatSeconds(lockedSecs)}
      </div>
    {:else if error || failure}
      <div class="fail" role="alert">{error ?? failure}</div>
    {/if}

    {#if !setupRequired && mode === 'register'}
      <label class="field">Invite code<input type="text" bind:value={inviteCode} autocomplete="off" required /></label>
    {/if}

    {#if !createdOwner}
      <label class="field">
        Username
        <input type="text" bind:value={username} autocomplete="username" minlength="2" required />
      </label>
      <label class="field">
        Password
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
      <label class="field">Library name<input type="text" bind:value={libraryName} /></label>
      <label class="field">
        Music folder (optional)
        <input type="text" bind:value={libraryPath} placeholder="/music" />
      </label>
    {/if}

    <button class="submit" type="submit" disabled={busy || incomplete}>
      {#if createdOwner}
        {libraryPath.trim() ? 'Add library' : 'Continue'}
      {:else if setupRequired || mode === 'register'}
        Create account
      {:else}
        Sign in
      {/if}
    </button>
    {#if !setupRequired}
      <button
        type="button"
        class="text-btn"
        onclick={() => {
          mode = mode === 'login' ? 'register' : 'login';
          error = null;
          lockedUntil = 0;
        }}
      >{mode === 'login' ? 'Use an invite code' : 'Sign in'}</button>
    {/if}
  </form>
</main>

<style>
  main {
    display: grid;
    height: 100%;
    padding: 24px;
    background: radial-gradient(circle at top right, var(--soft), transparent 60%), var(--bg);
  }
  form {
    display: flex;
    flex-direction: column;
    gap: 16px;
    width: 100%;
    max-width: 340px;
    margin: auto;
  }
  h1 {
    --icon: 28px;
    display: flex;
    align-items: center;
    gap: 12px;
    margin: 0 0 8px;
    font-size: 25px;
    font-weight: 700;
  }
  h1 :global(svg) {
    color: var(--accent);
  }
  .submit {
    height: 46px;
    margin-top: 8px;
    background: var(--accent);
    border-radius: 4px;
    color: var(--on-accent);
    font-weight: 700;
    text-align: center;
  }
  .submit:focus-visible {
    outline-offset: 2px;
  }
  .text-btn {
    align-self: center;
  }
</style>

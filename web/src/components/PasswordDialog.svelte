<script lang="ts">
  import { api } from '../lib/api';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';

  let { onClose }: { onClose: () => void } = $props();

  let current = $state('');
  let next = $state('');
  let repeated = $state('');
  let busy = $state(false);
  let error = $state<string | null>(null);

  async function save() {
    if (busy) return;
    if (next !== repeated) {
      error = 'New passwords do not match';
      return;
    }
    busy = true;
    error = null;
    try {
      const { revoked_api_keys: keys } = await api.changePassword(current, next, true);
      ui.say(keys ? `Password changed, ${keys} API ${keys === 1 ? 'key' : 'keys'} deleted` : 'Password changed');
      onClose();
    } catch (err) {
      error = err instanceof Error ? err.message : 'Failed changing the password';
    } finally {
      busy = false;
    }
  }
</script>

<Dialog title="Password" {onClose} onSubmit={() => void save()}>
  {#if error}<div class="fail" role="alert">{error}</div>{/if}
  <label class="field">
    Current password
    <input type="password" autocomplete="current-password" bind:value={current} required />
  </label>
  <label class="field">
    New password
    <input type="password" autocomplete="new-password" minlength="8" bind:value={next} required />
  </label>
  <label class="field">
    Repeat new password
    <input type="password" autocomplete="new-password" minlength="8" bind:value={repeated} required />
  </label>
  {#snippet actions()}
    <button type="button" class="text-btn quiet" onclick={onClose}>Cancel</button>
    <button type="submit" class="text-btn" disabled={busy || !current || !next || !repeated}>Change</button>
  {/snippet}
</Dialog>

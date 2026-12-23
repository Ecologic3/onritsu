<script lang="ts">
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';

  interface Props {
    title: string;
    /** Only shown this once. */
    secret: string;
    onClose: () => void;
  }

  let { title, secret, onClose }: Props = $props();

  let secretEl: HTMLElement | null = $state(null);

  /** navigator.clipboard only exists on https and localhost. */
  function copyBySelection(): boolean {
    if (!secretEl) return false;
    window.getSelection()?.selectAllChildren(secretEl);
    try {
      return document.execCommand('copy');
    } catch {
      return false;
    }
  }

  async function copy() {
    let copied = false;
    try {
      if (navigator.clipboard) {
        await navigator.clipboard.writeText(secret);
        copied = true;
      }
    } catch {
      // fall through to the selection copy
    }
    if (copied || copyBySelection()) ui.say('Copied');
    else ui.fail(null, 'Copying failed');
  }
</script>

<Dialog {title} {onClose}>
  <div class="quiet">Shown once</div>
  <code bind:this={secretEl}>{secret}</code>
  {#snippet actions()}
    <button type="button" class="text-btn quiet" onclick={onClose}>Close</button>
    <button type="button" class="text-btn" onclick={() => void copy()}>Copy</button>
  {/snippet}
</Dialog>

<style>
  .quiet {
    color: var(--muted);
    font-size: 13px;
  }
  code {
    overflow-wrap: anywhere;
    font-size: 14px;
    user-select: all;
  }
</style>

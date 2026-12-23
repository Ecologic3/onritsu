<script lang="ts">
  import type { Snippet } from 'svelte';
  import { dialog } from '../lib/dialog';

  interface Props {
    title: string;
    onClose: () => void;
    /** Makes the dialog a form. */
    onSubmit?: () => void;
    children?: Snippet;
    /** The buttons at the bottom right. */
    actions: Snippet;
  }

  let { title, onClose, onSubmit, children, actions }: Props = $props();
</script>

<div class="scrim">
  <div class="dialog" role="dialog" aria-modal="true" aria-label={title} {@attach dialog(() => onClose())}>
    <h2>{title}</h2>
    <form
      onsubmit={(e) => {
        e.preventDefault();
        onSubmit?.();
      }}
    >
      {#if children}<div class="body scroll">{@render children()}</div>{/if}
      <div class="actions">{@render actions()}</div>
    </form>
  </div>
</div>

<style>
  .scrim {
    position: fixed;
    inset: 0;
    z-index: 50;
    display: grid;
    place-items: center;
    padding: 20px;
    background: rgba(0, 0, 0, 0.5);
  }
  .dialog,
  form {
    display: flex;
    flex-direction: column;
    min-height: 0;
  }
  .dialog {
    width: 100%;
    max-width: 420px;
    max-height: 100%;
    background: var(--up);
    border: 1px solid var(--line);
    outline: none;
  }
  h2 {
    margin: 0;
    padding: 18px 20px 10px;
    font-size: 17px;
    font-weight: 700;
    overflow-wrap: anywhere;
  }
  .body {
    display: flex;
    flex-direction: column;
    gap: 14px;
    padding: 4px 20px 10px;
  }
  .actions {
    display: flex;
    justify-content: flex-end;
    gap: 8px;
    padding: 4px 12px 8px;
  }
</style>

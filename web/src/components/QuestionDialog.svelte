<script lang="ts">
  import { untrack } from 'svelte';
  import { ui } from '../lib/ui.svelte';
  import Dialog from './Dialog.svelte';

  const question = ui.question!;
  let value = $state(untrack(() => question.value ?? ''));
  const empty = $derived(question.value !== null && !question.canBeEmpty && !value.trim());

  function submit() {
    if (!empty) question.answer(value.trim());
  }
</script>

<Dialog title={question.title} onClose={() => question.answer(null)} onSubmit={submit}>
  {#snippet children()}
    {#if question.value !== null}
      <label class="field">
        Name
        <!-- svelte-ignore a11y_autofocus -->
        <input type="text" autofocus autocomplete="off" bind:value />
      </label>
    {/if}
  {/snippet}
  {#snippet actions()}
    <button type="button" class="text-btn quiet" onclick={() => question.answer(null)}>Cancel</button>
    <button type="submit" class={['text-btn', { danger: question.danger }]} disabled={empty}>{question.confirm}</button>
  {/snippet}
</Dialog>

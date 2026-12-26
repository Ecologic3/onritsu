<script lang="ts">
  interface Props {
    label: string;
    checked: boolean;
    value?: string;
    disabled?: boolean;
    onChange: (checked: boolean) => void;
  }

  let { label, checked, value, disabled = false, onChange }: Props = $props();
</script>

<button class="entry" role="switch" aria-checked={checked} {disabled} onclick={() => onChange(!checked)}>
  <span class="grow">{label}</span>
  {#if value}<span class="value num">{value}</span>{/if}
  <span class="switch"></span>
</button>

<style>
  .switch {
    position: relative;
    flex: none;
    width: 34px;
    height: 18px;
    background: var(--idle);
    border-radius: 9px;
  }
  .switch::after {
    content: '';
    position: absolute;
    top: 2px;
    left: 2px;
    width: 14px;
    height: 14px;
    background: var(--text);
    border-radius: 50%;
    transition: translate 150ms;
  }
  [aria-checked='true'] .switch {
    background: var(--accent);
  }
  [aria-checked='true'] .switch::after {
    background: var(--on-accent);
    translate: 16px;
  }
</style>

<script lang="ts">
  interface Props {
    error: unknown;
    onRetry: () => void;
  }

  let { error, onRetry }: Props = $props();
</script>

<div class="empty" role="alert">
  <span class="fail">{error instanceof Error ? error.message : 'Loading failed'}</span>
  <button class="text-btn" onclick={onRetry}>Retry</button>
</div>

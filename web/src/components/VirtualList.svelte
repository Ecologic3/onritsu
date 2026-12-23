<script lang="ts" generics="T">
  import type { Snippet } from 'svelte';

  interface Props {
    items: T[];
    key: (item: T, index: number) => string | number;
    children: Snippet<[T, number]>;
    /** Expected row height; replaced by the real one after the first render. */
    rowHeight: number;
    gap: number;
    /** Lays items out as a grid with at least this column width. */
    minColumnWidth?: number;
  }

  let { items, key, children, rowHeight, gap, minColumnWidth }: Props = $props();

  const OVERSCAN = 10;

  let el: HTMLDivElement | null = $state(null);
  let width = $state(0);
  let measured = $state(0);
  let firstRow = $state(0);
  let lastRow = $state(20);

  const columns = $derived(
    minColumnWidth ? Math.max(1, Math.floor((width + gap) / (minColumnWidth + gap))) : 1,
  );
  const step = $derived((measured || rowHeight) + gap);
  const rows = $derived(Math.ceil(items.length / columns));
  const start = $derived(Math.max(0, Math.min(firstRow, rows - 1)));
  const end = $derived(Math.max(start, Math.min(lastRow, rows)));
  const visible = $derived(items.slice(start * columns, end * columns));

  function scrollParent(node: HTMLElement): HTMLElement | null {
    for (let p = node.parentElement; p && p !== document.body; p = p.parentElement) {
      if (/auto|scroll/.test(getComputedStyle(p).overflowY)) return p;
    }
    return null;
  }

  $effect(() => {
    const node = el;
    if (!node) return;
    const parent = scrollParent(node);

    function update() {
      const top = node!.getBoundingClientRect().top;
      const view = parent?.getBoundingClientRect();
      const from = (view?.top ?? 0) - top;
      const to = (view?.bottom ?? window.innerHeight) - top;
      firstRow = Math.max(0, Math.floor(from / step) - OVERSCAN);
      lastRow = Math.max(0, Math.ceil(to / step) + OVERSCAN);
    }

    const target: HTMLElement | Window = parent ?? window;
    target.addEventListener('scroll', update, { passive: true });
    window.addEventListener('resize', update);
    // Content above the list moves it without a scroll event.
    const ro = new ResizeObserver(() => {
      width = node.clientWidth;
      update();
    });
    ro.observe(node);
    ro.observe(document.body);
    update();
    return () => {
      target.removeEventListener('scroll', update);
      window.removeEventListener('resize', update);
      ro.disconnect();
    };
  });

  $effect(() => {
    void visible;
    void width;
    const row = el?.firstElementChild;
    if (row) measured = row.getBoundingClientRect().height;
  });
</script>

<div
  bind:this={el}
  class={['list', { grid: minColumnWidth !== undefined }]}
  style:gap={`${gap}px`}
  style:grid-template-columns={minColumnWidth ? `repeat(${columns}, minmax(0, 1fr))` : undefined}
  style:padding-top={`${start * step}px`}
  style:padding-bottom={`${Math.max(0, rows - end) * step}px`}
>
  {#each visible as item, i (key(item, start * columns + i))}
    {@render children(item, start * columns + i)}
  {/each}
</div>

<style>
  .list {
    display: flex;
    flex-direction: column;
    overflow-anchor: none;
  }
  .list.grid {
    display: grid;
    align-content: start;
  }
</style>

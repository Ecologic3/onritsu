<script lang="ts" generics="T">
  import { onMount, tick, type Snippet } from 'svelte';

  interface Props {
    items: T[];
    key: (item: T, index: number) => string | number;
    children: Snippet<[T, number]>;
    /** Expected row height; replaced by the real one after the first render. */
    rowHeight: number;
    /** Row that is in view at first. */
    initial?: number;
  }

  let { items, key, children, rowHeight, initial = 0 }: Props = $props();

  const OVERSCAN = 10;

  let el: HTMLDivElement | null = $state(null);
  let measured = $state(0);
  let firstRow = $state(0);
  let lastRow = $state(20);

  const step = $derived(measured || rowHeight);
  const start = $derived(Math.max(0, Math.min(firstRow, items.length - 1)));
  const end = $derived(Math.max(start, Math.min(lastRow, items.length)));
  const visible = $derived(items.slice(start, end));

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
    const ro = new ResizeObserver(update);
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
    const row = el?.firstElementChild;
    if (row) measured = row.getBoundingClientRect().height;
  });

  onMount(() => {
    const parent = scrollParent(el!);
    if (initial <= 0 || !parent) return;
    // The list needs its full height before it can scroll that far.
    void tick().then(() => {
      parent.scrollTop = (initial + 0.5) * step - parent.clientHeight / 2;
    });
  });
</script>

<div
  bind:this={el}
  class="list"
  style:padding-top={`${start * step}px`}
  style:padding-bottom={`${Math.max(0, items.length - end) * step}px`}
>
  {#each visible as item, i (key(item, start + i))}
    {@render children(item, start + i)}
  {/each}
</div>

<style>
  .list {
    overflow-anchor: none;
  }
</style>

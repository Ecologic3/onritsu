<script lang="ts">
  import type { ComponentProps, Snippet } from 'svelte';
  import type { Reorder } from '../lib/reorder.svelte';
  import Cover from './Cover.svelte';
  import Grip from './Grip.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    title: string;
    sub?: string;
    /** Stands in place of `sub`. */
    failed?: string;
    cover: Omit<ComponentProps<typeof Cover>, 'size'>;
    favorite?: boolean;
    /** Text at the right end. */
    end: string;
    playing?: boolean;
    /** Set while selecting. */
    selected?: boolean;
    onOpen: (e: MouseEvent) => void;
    onMenu?: (at: Element | DOMRect) => void;
    /** Stands in place of the menu button. */
    action?: Snippet;
    /** Set while the rows can be moved. */
    reorder?: Reorder;
    index?: number;
    /** This is the copy that follows the pointer. */
    lifted?: boolean;
  }

  let {
    title,
    sub,
    failed,
    cover,
    favorite = false,
    end,
    playing = false,
    selected,
    onOpen,
    onMenu,
    action,
    reorder,
    index = 0,
    lifted = false,
  }: Props = $props();

  const shift = $derived(lifted ? 0 : reorder?.shift(index));
  const away = $derived(!lifted && reorder?.from === index);

  function handleContextMenu(e: MouseEvent) {
    if (!onMenu || reorder) return;
    e.preventDefault();
    onMenu(new DOMRect(e.clientX, e.clientY, 0, 0));
  }
</script>

<div
  class={['row', { playing, selected, still: reorder }]}
  role="listitem"
  style:translate={shift ? `0 ${shift}px` : undefined}
  style:visibility={away ? 'hidden' : undefined}
  oncontextmenu={handleContextMenu}
>
  <button
    class="main"
    aria-pressed={selected}
    aria-current={playing ? 'true' : undefined}
    aria-disabled={reorder ? 'true' : undefined}
    tabindex={reorder ? -1 : undefined}
    onclick={(e) => { if (!reorder) onOpen(e); }}
  >
    {#if selected !== undefined}<span class="check"></span>{/if}
    <Cover {...cover} size={128} />
    <span class="text">
      <span class="title cut">{title}</span>
      {#if failed}
        <span class="sub fail"><span class="cut">{failed}</span></span>
      {:else if sub}
        <span class="sub">
          {#if favorite}<Icon name="favorite" />{/if}
          <span class="cut">{sub}</span>
        </span>
      {/if}
    </span>
    <span class="end num">{end}</span>
  </button>
  {#if reorder}
    <Grip {reorder} {index} label={title} />
  {:else if action}
    {@render action()}
  {:else if onMenu}
    <button
      class="icon-btn"
      aria-label="More"
      aria-haspopup="menu"
      onclick={(e) => onMenu(e.currentTarget)}
    ><Icon name="more" /></button>
  {/if}
</div>

<style>
  .row {
    position: relative;
    display: flex;
    align-items: center;
    padding-inline: var(--inset) 4px;
  }
  .row:not(:has(> :nth-child(2))) {
    padding-inline-end: var(--inset);
  }
  .row:hover:not(.still),
  .row.selected {
    background: var(--hover);
  }
  .row.playing {
    background: var(--soft);
  }
  .row.playing::before {
    content: '';
    position: absolute;
    inset: 0 auto 0 0;
    width: 3px;
    background: var(--accent);
  }
  .still .main {
    cursor: default;
  }
  .main {
    flex: 1;
    display: flex;
    align-items: center;
    gap: 12px;
    padding-block: 7px;
  }
  .text {
    flex: 1;
  }
  .title {
    display: block;
  }
  .sub {
    display: flex;
    align-items: center;
    gap: 5px;
    color: var(--muted);
    font-size: 12.5px;
  }
  .sub.fail {
    color: var(--danger);
  }
  .sub :global(svg) {
    --icon: 13px;
    color: var(--heart);
  }
  .end {
    color: var(--muted);
    font-size: 13.5px;
  }
  .playing .title {
    color: var(--accent);
    font-weight: 700;
  }
  .playing .end {
    color: var(--accent);
  }
  .check {
    flex: none;
    width: 18px;
    height: 18px;
    border: 2px solid var(--muted);
  }
  .selected .check {
    background: var(--accent);
    border-color: var(--accent);
  }

  @media (max-width: 860px) {
    .main {
      padding-block: 8px;
    }
  }
</style>

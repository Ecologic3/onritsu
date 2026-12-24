<script lang="ts">
  import type { ComponentProps } from 'svelte';
  import Cover from './Cover.svelte';
  import Icon from './Icon.svelte';

  interface Props {
    title: string;
    sub?: string;
    cover: Omit<ComponentProps<typeof Cover>, 'size'>;
    favorite?: boolean;
    /** Text at the right end. */
    end: string;
    playing?: boolean;
    /** Set while selecting. */
    selected?: boolean;
    onOpen: (e: MouseEvent) => void;
    onMenu?: (at: Element | DOMRect) => void;
  }

  let {
    title,
    sub,
    cover,
    favorite = false,
    end,
    playing = false,
    selected,
    onOpen,
    onMenu,
  }: Props = $props();

  function handleContextMenu(e: MouseEvent) {
    if (!onMenu) return;
    e.preventDefault();
    onMenu(new DOMRect(e.clientX, e.clientY, 0, 0));
  }
</script>

<div class={['row', { playing, selected }]} role="listitem" oncontextmenu={handleContextMenu}>
  <button
    class="main"
    aria-pressed={selected}
    aria-current={playing ? 'true' : undefined}
    onclick={onOpen}
  >
    {#if selected !== undefined}<span class="check"></span>{/if}
    <Cover {...cover} size={128} />
    <span class="text">
      <span class="title cut">{title}</span>
      {#if sub}
        <span class="sub">
          {#if favorite}<Icon name="favorite" />{/if}
          <span class="cut">{sub}</span>
        </span>
      {/if}
    </span>
    <span class="end num">{end}</span>
  </button>
  {#if onMenu}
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
  .row:not(:has(.icon-btn)) {
    padding-inline-end: var(--inset);
  }
  .row:hover,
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

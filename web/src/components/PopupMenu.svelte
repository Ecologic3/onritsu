<script lang="ts">
  import { dialog } from '../lib/dialog';
  import { ui, type MenuItem } from '../lib/ui.svelte';
  import Icon from './Icon.svelte';

  const WIDTH = 236;
  const EDGE = 8;

  const entries = $derived((ui.menu?.entries() ?? []).filter((entry) => entry !== false));

  function run(item: MenuItem) {
    if (!item.stays) ui.closeMenu();
    item.run();
  }

  /** Below the button, or above it when there is no room. */
  function place(node: HTMLElement) {
    const { left, right, top, bottom } = ui.menu!.at;
    const height = node.offsetHeight;
    const x = Math.min(right > left ? right - WIDTH : left, window.innerWidth - WIDTH - EDGE);
    const y = bottom + height > window.innerHeight - EDGE ? top - height : bottom;
    node.style.setProperty('--x', `${Math.max(EDGE, x)}px`);
    node.style.setProperty('--y', `${Math.max(EDGE, y)}px`);
  }

  function handleKeydown(e: KeyboardEvent & { currentTarget: HTMLElement }) {
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
    e.preventDefault();
    const items = [...e.currentTarget.querySelectorAll<HTMLElement>('button:enabled')];
    const at = items.indexOf(document.activeElement as HTMLElement);
    const step = e.key === 'ArrowDown' ? 1 : -1;
    items.at(at < 0 && step < 0 ? -1 : (at + step) % items.length)?.focus();
  }
</script>

{#if ui.menu}
  {#key ui.menu}
    <div class="scrim" role="presentation" onclick={() => ui.closeMenu()} oncontextmenu={(e) => { e.preventDefault(); ui.closeMenu(); }}></div>
    <div
      class="menu scroll"
      role="menu"
      tabindex="-1"
      aria-label={ui.menu.title}
      onkeydown={handleKeydown}
      {@attach place}
      {@attach dialog(() => ui.closeMenu())}
    >
      <div class="title cut">{ui.menu.title}</div>
      {#each entries as entry, i (i)}
        {#if entry}
          <button
            role={entry.active === undefined ? 'menuitem' : 'menuitemradio'}
            aria-checked={entry.active}
            class={{ on: entry.active, danger: entry.danger }}
            disabled={entry.disabled}
            onclick={() => run(entry)}
          >
            {#if entry.icon}<Icon name={entry.icon} />{/if}
            <span class="cut">{entry.label}</span>
          </button>
        {:else}
          <hr />
        {/if}
      {/each}
    </div>
  {/key}
{/if}

<style>
  .scrim {
    position: fixed;
    inset: 0;
    z-index: 60;
  }
  .menu {
    --icon: 18px;
    position: fixed;
    left: var(--x);
    top: var(--y);
    z-index: 61;
    width: 236px;
    max-height: calc(100dvh - 16px);
    padding-block: 5px;
    background: var(--up);
    border: 1px solid var(--line);
    box-shadow: 0 10px 30px rgba(0, 0, 0, 0.35);
    outline: none;
  }
  .title {
    margin-bottom: 5px;
    padding: 7px 16px 9px;
    border-bottom: 1px solid var(--line);
    color: var(--muted);
    font-size: 13px;
  }
  button {
    display: flex;
    align-items: center;
    gap: 13px;
    width: 100%;
    min-height: 38px;
    padding-inline: 16px;
  }
  button :global(svg) {
    color: var(--muted);
  }
  button:hover:enabled {
    background: var(--hover);
  }
  button.on,
  button.on :global(svg) {
    color: var(--accent);
  }
  button.danger,
  button.danger :global(svg) {
    color: var(--danger);
  }
  hr {
    margin: 5px 0;
    border: 0;
    border-top: 1px solid var(--line);
  }

  @media (max-width: 860px) {
    .scrim {
      background: rgba(0, 0, 0, 0.5);
    }
    .menu {
      inset: auto 0 0;
      width: auto;
      max-height: 80dvh;
      padding-bottom: calc(14px + env(safe-area-inset-bottom));
      border-width: 1px 0 0;
    }
    .title {
      padding-inline: 20px;
      color: var(--text);
      font-size: 15px;
    }
    button {
      min-height: 48px;
      padding-inline: 20px;
    }
  }
</style>

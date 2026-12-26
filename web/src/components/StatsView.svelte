<script lang="ts">
  import { onMount } from 'svelte';
  import { readable, toHex, type Rgb } from '../lib/accent';
  import { ApiError, api, type StatsRange, type StatsResponse } from '../lib/api';
  import { appearance, colorOf } from '../lib/appearance.svelte';
  import { nav } from '../lib/nav.svelte';
  import { page } from '../lib/page.svelte';
  import { player } from '../lib/player.svelte';
  import { barOf, dateName, formatListened, periodsOf, recordsOf, wallOf, type Share, type Tile, type Unit } from '../lib/stats';
  import { ui } from '../lib/ui.svelte';
  import Cover from './Cover.svelte';
  import Icon from './Icon.svelte';
  import LoadError from './LoadError.svelte';

  const RANGES: Array<[StatsRange, string]> = [
    ['week', 'Week'],
    ['month', 'Month'],
    ['year', 'Year'],
    ['all', 'All time'],
  ];
  const ACTIVITY: Record<Unit, string> = {
    day: 'Daily activity',
    week: 'Weekly activity',
    month: 'Monthly activity',
    year: 'Yearly activity',
  };
  const WALL = 14;
  const FEW_SONGS = 4;
  const FEW_ARTISTS = 6;
  const CHART = 160;
  const STRIP = 44;

  type Song = StatsResponse['tracks'][number];

  let stats = $state.raw<StatsResponse | null>(null);
  let error = $state<unknown>(null);
  let loadSeq = 0;

  /** The song that stands out in all bars. */
  let marked = $state<number | null>(null);
  let onWall = $state(1);
  let openPeriod = $state(0);
  let allSongs = $state(false);
  let openArtist = $state<string | null>(null);
  let allArtists = $state(false);

  let width = $state(0);
  let column = $state(0);
  let scrolled = $state(0);
  /** Colors of the covers that do not fill their tile. */
  let colors = $state.raw<Record<string, Rgb | null>>({});

  const today = new Date().toLocaleDateString('sv-SE');
  const songs = $derived(stats?.tracks ?? []);
  const first = $derived(songs.at(0));
  const wall = $derived(wallOf(songs.slice(1, 1 + WALL).map((song, i) => [i + 1, song.plays] as const)));
  const activity = $derived(periodsOf(stats?.days ?? [], page.statsRange, today));
  const period = $derived(activity.periods.at(openPeriod));
  const records = $derived(recordsOf(stats?.days ?? []));
  const artists = $derived(stats?.artists.slice(0, allArtists ? undefined : FEW_ARTISTS) ?? []);

  const count = (plays: number) => `${plays} ${plays === 1 ? 'play' : 'plays'}`;
  const most = (rows: Array<{ plays: number }>) => Math.max(1, ...rows.map((row) => row.plays));

  async function load(range: StatsRange) {
    const seq = ++loadSeq;
    page.statsRange = range;
    error = null;
    try {
      const res = await api.stats(range);
      const top = res.tracks.at(0);
      const url = top && coverUrl(top, 128);
      const color = url ? await colorOf(url) : null;
      if (seq !== loadSeq) return;
      // First the color, so that nothing appears in another one.
      page.accent = color;
      stats = res;
      marked = null;
      onWall = 1;
      allSongs = false;
      openArtist = null;
      openPeriod = activity.periods.map((p) => p.plays > 0).lastIndexOf(true);
    } catch (err) {
      if (seq !== loadSeq) return;
      stats = null;
      error = err;
    }
  }

  async function play(song: Song) {
    try {
      player.playList([await api.track(song.track_id)], 0, page.source);
    } catch (err) {
      const gone = err instanceof ApiError && err.status === 404;
      if (gone) ui.fail(null, `Song not in library: ${song.title}`);
      else ui.fail(err, 'This song cannot be played');
    }
  }

  function mark(track: number) {
    marked = marked === track ? null : track;
    if (track >= 1 && track <= WALL) onWall = track;
  }

  const coverUrl = (song: Song, size: number) => (song.cover_hash ? api.coverUrl(song.track_id, size, song.cover_hash) : null);
  const isWide = (tile: Tile) => tile.h > STRIP - 4 && tile.w > tile.h * 1.6;

  /** The color of a song, once its cover has been looked at. */
  function colorFor(song: Song): string | undefined {
    const url = coverUrl(song, 128);
    if (!url) return undefined;
    const color = colors[url];
    if (color === undefined) void colorOf(url).then((found) => { colors = { ...colors, [url]: found }; });
    return color === undefined ? undefined : toHex(readable(color, appearance.theme));
  }

  /** The picture behind the header moves with the page. */
  function followScroll(node: HTMLElement) {
    const scroller = node.closest('.scroll');
    const handleScroll = () => { scrolled = scroller?.scrollTop ?? 0; };
    scroller?.addEventListener('scroll', handleScroll, { passive: true });
    return () => scroller?.removeEventListener('scroll', handleScroll);
  }

  onMount(() => {
    void load(page.statsRange);
    return () => {
      loadSeq++;
      page.accent = null;
    };
  });
</script>

{#snippet picture(song: Song, size: number)}
  <Cover id={song.cover_hash ? song.track_id : null} hash={song.cover_hash} {size} />
{/snippet}

{#snippet bar(shares: readonly Share[], w: number, h: number)}
  <span class="bar" style:width="{w}px" style:height="{h}px">
    {#each barOf(shares, w, h) as tile (tile.track === null ? null : songs[tile.track].track_id)}
      {const song = $derived(tile.track === null ? null : songs[tile.track])}
      <span
        class={['tile', { faint: marked !== null && marked !== tile.track }]}
        title={song && `${song.title}: ${tile.plays}`}
        style:left="{tile.x}px"
        style:top="{tile.y}px"
        style:width="{Math.max(1, tile.w - 1)}px"
        style:height="{Math.max(1, tile.h - 1)}px"
        style:background={song && isWide(tile) ? colorFor(song) : undefined}
      >
        {#if song}<span style:width={isWide(tile) ? `${tile.h}px` : '100%'}>{@render picture(song, 128)}</span>{/if}
      </span>
    {/each}
  </span>
{/snippet}

{#snippet list(rows: ReadonlyArray<readonly [track: number, plays: number, listenedMs: number]>)}
  {#each rows as [track, plays, listenedMs] (songs[track].track_id)}
    {const song = $derived(songs[track])}
    <div class={['song', { on: marked === track }]}>
      <button aria-pressed={marked === track} onclick={() => mark(track)}>
        {@render picture(song, 128)}
        <span class="grow"><span class="cut">{song.title}</span><span class="sub cut">{song.artist}</span></span>
        <span class="end num"><span>{count(plays)}</span><span class="sub">{formatListened(listenedMs)}</span></span>
      </button>
      <button class="icon-btn" aria-label={`Play ${song.title}`} title="Play" onclick={() => void play(song)}><Icon name="play" /></button>
    </div>
  {/each}
{/snippet}

<div class="stats" {@attach followScroll}>
  {#if first && !error}
    <div class="behind" style:--column="{column}px">
      {#key first.track_id}<div style:translate="0 {-scrolled}px">{@render picture(first, 1024)}</div>{/key}
    </div>
  {/if}

  <div class="ranges">
    {#each RANGES as [value, label] (value)}
      <button
        class={['text-btn', { quiet: page.statsRange !== value }]}
        aria-pressed={page.statsRange === value}
        onclick={() => void load(value)}
      >{label}</button>
    {/each}
  </div>

  {#if error}
    <LoadError {error} onRetry={() => void load(page.statsRange)} />
  {:else if stats}
    <div class="columns">
      <section bind:clientWidth={column}>
        {#if first}
          <div class="first">
            <span class="plays num">{first.plays}</span>
            <span class="grow"><b>{first.title}</b><span class="sub cut">{first.artist}</span></span>
            <button class="icon-btn" aria-label={`Play ${first.title}`} title="Play" onclick={() => void play(first)}><Icon name="play" /></button>
          </div>
        {/if}
        <div class="totals num">
          <span><b>{formatListened(stats.total_listened_ms)}</b><span class="sub">Listening time</span></span>
          <span><b>{stats.total_plays}</b><span class="sub">Plays</span></span>
          <span><b>{songs.length}</b><span class="sub">Songs</span></span>
        </div>

        {#if wall.tiles.length > 0}
          {const chosen = $derived(songs[onWall])}
          <h2 class="heading">Top songs</h2>
          <div class="wall" style:aspect-ratio="100 / {wall.height}">
            {#each wall.tiles as tile (songs[tile.track!].track_id)}
              {const song = $derived(songs[tile.track!])}
              <button
                class={{ on: onWall === tile.track }}
                aria-label={`${song.title}: ${count(song.plays)}`}
                aria-pressed={marked === tile.track}
                title={song.title}
                style:left="{tile.x}%"
                style:top="{(tile.y / wall.height) * 100}%"
                style:width="{tile.w}%"
                style:height="{(tile.h / wall.height) * 100}%"
                style:font-size="{Math.max(14, Math.min(64, Math.min(tile.w, tile.h) * 1.05))}px"
                onclick={() => mark(tile.track!)}
              >{@render picture(song, tile.w > 34 ? 512 : 256)}<b class="num">{song.plays}</b></button>
            {/each}
          </div>
          <div class="chosen">
            <span class="grow"><b class="cut">{chosen.title}</b><span class="sub cut">{chosen.artist}</span></span>
            <span class="end num"><span>{count(chosen.plays)}</span><span class="sub">{formatListened(chosen.listened_ms)}</span></span>
            <button class="icon-btn" aria-label={`Play ${chosen.title}`} title="Play" onclick={() => void play(chosen)}><Icon name="play" /></button>
          </div>
        {/if}
      </section>

      {#if period}
        {const highest = $derived(most(activity.periods))}
        {const barWidth = $derived(Math.min(64, (width - 4 * (activity.periods.length - 1)) / activity.periods.length))}
        <section>
          <h2 class="heading">{ACTIVITY[activity.unit]}</h2>
          <div class="periods num" bind:clientWidth={width}>
            {#each activity.periods as { label, name, plays, songs: played }, i (name)}
              {const shown = $derived(marked === null ? plays : (played.find(([track]) => track === marked)?.[1] ?? 0))}
              <button
                class={{ on: openPeriod === i }}
                style:width="{barWidth}px"
                aria-label={`${name}: ${count(plays)}`}
                aria-pressed={openPeriod === i}
                onclick={() => { openPeriod = i; allSongs = false; }}
              >
                {#if shown > 0}<b>{shown}</b>{/if}
                {#if plays > 0 && width > 0}{@render bar(played, barWidth, Math.max(3, (plays / highest) * CHART))}{/if}
                <span class="label">{activity.unit !== 'week' || activity.periods.length < 8 || i % 2 === 0 ? label : ''}</span>
              </button>
            {/each}
          </div>
          <div class="period num"><b>{period.name}</b><span class="sub">{count(period.plays)}, {formatListened(period.listenedMs)}</span></div>
          {@render list(allSongs ? period.songs : period.songs.slice(0, FEW_SONGS))}
          {#if period.songs.length > FEW_SONGS}
            <button class="text-btn more" onclick={() => { allSongs = !allSongs; }}>
              {allSongs ? 'Show less' : `Show all ${period.songs.length}`}
            </button>
          {/if}

          <h2 class="heading">Top artists</h2>
          {#each artists as artist (artist.artist)}
            {const open = $derived(openArtist === artist.artist)}
            {const rows = $derived(artist.tracks.map((track) => [track, songs[track].plays, songs[track].listened_ms] as const))}
            <button class="artist" aria-expanded={open} onclick={() => { openArtist = open ? null : artist.artist; marked = null; }}>
              <span class="line"><b class="cut">{artist.artist}</b><span class="sub num">{count(artist.plays)}, {formatListened(artist.listened_ms)}</span></span>
              {#if width > 0}{@render bar(rows, Math.max(3, (artist.plays / most(artists)) * width), STRIP)}{/if}
            </button>
            {#if open}
              {@render list(rows)}
              <button class="text-btn more" onclick={() => nav.go({ tab: 'artists', artist: artist.artist })}>Go to artist</button>
            {/if}
          {/each}
          {#if stats.artists.length > FEW_ARTISTS}
            <button class="text-btn more" onclick={() => { allArtists = !allArtists; }}>
              {allArtists ? 'Show less' : `Show all ${stats.artists.length}`}
            </button>
          {/if}

          <h2 class="heading">Records</h2>
          {#if records.repeat && records.repeat.plays > 1}
            <div class="entry">
              <span class="grow">On repeat</span>
              <span class="value">{songs[records.repeat.track].title}, {records.repeat.plays} times on {dateName(records.repeat.day, today)}</span>
            </div>
          {/if}
          {#if records.busiest}
            <div class="entry">
              <span class="grow">Busiest day</span>
              <span class="value">{dateName(records.busiest.day, today)}, {count(records.busiest.plays)}</span>
            </div>
          {/if}
          <div class="entry"><span class="grow">Skipped</span><span class="value num">{stats.skipped_plays}</span></div>
        </section>
      {/if}
    </div>
  {/if}
</div>

<style>
  .stats {
    --picture: min(112vw, 480px, 80vh);
    padding-bottom: 24px;
  }
  .sub {
    display: block;
    color: var(--muted);
    font-size: 13px;
  }
  .grow {
    flex: 1;
  }
  .grow > :global(*) {
    display: block;
  }
  .end {
    flex: none;
    text-align: end;
  }
  .end > span {
    display: block;
  }
  b {
    font-weight: 700;
  }

  /* Lies behind the header, outside of the part that scrolls. Its top stays faint to keep the header readable. */
  .behind {
    --cover: 100%;
    --cover-radius: 0;
    position: absolute;
    inset: 0 0 auto;
    z-index: -1;
    height: var(--picture);
    pointer-events: none;
    -webkit-mask: linear-gradient(rgb(0 0 0 / 0.22), rgb(0 0 0 / 0.3) 24%, #000 42%);
    mask: linear-gradient(rgb(0 0 0 / 0.22), rgb(0 0 0 / 0.3) 24%, #000 42%);
  }
  .behind > div {
    height: 100%;
    -webkit-mask: linear-gradient(#000 55%, transparent 97%);
    mask: linear-gradient(#000 55%, transparent 97%);
  }
  .behind :global(.cover) {
    height: 100%;
    aspect-ratio: auto;
    background: none;
  }
  .ranges {
    display: flex;
    padding-inline: calc(var(--inset) - 8px);
  }
  .stats:has(.behind) .ranges .quiet {
    color: var(--text);
  }
  .first {
    display: flex;
    align-items: flex-end;
    gap: 14px;
    /* Down to the lower edge of the picture, below the header and the ranges. */
    min-height: calc(var(--picture) - 104px);
    padding: 0 4px 4px var(--inset);
  }
  .first .plays {
    color: var(--accent);
    font-size: 84px;
    font-weight: 900;
    line-height: 0.82;
    letter-spacing: -3px;
  }
  .first b {
    display: -webkit-box;
    overflow: hidden;
    font-size: 20px;
    line-height: 1.15;
    overflow-wrap: anywhere;
    -webkit-box-orient: vertical;
    -webkit-line-clamp: 2;
    line-clamp: 2;
  }
  .totals {
    display: grid;
    grid-template-columns: 1.35fr 1fr 1fr;
    gap: 12px;
    padding: 20px var(--inset) 0;
  }
  .totals b {
    display: block;
    font-size: 25px;
    line-height: 1.1;
    white-space: nowrap;
  }

  .wall {
    position: relative;
  }
  .wall button {
    --cover: 100%;
    --cover-radius: 0;
    position: absolute;
    padding: 1px;
  }
  .wall :global(.cover) {
    height: 100%;
    aspect-ratio: auto;
  }
  .wall b {
    position: absolute;
    bottom: 4px;
    left: 8px;
    color: #fff;
    font-weight: 900;
    line-height: 1.1;
    text-shadow: 0 1px 10px #000, 0 0 3px #000;
  }
  .wall .on::after {
    position: absolute;
    inset: 1px;
    border: 3px solid var(--accent);
    content: '';
  }
  .chosen {
    display: flex;
    align-items: center;
    gap: 12px;
    min-height: 58px;
    padding: 8px 4px 0 var(--inset);
  }
  .chosen b {
    font-size: 17px;
    font-weight: 500;
  }

  /* A small wall of covers. */
  .bar {
    position: relative;
    display: block;
  }
  .tile {
    --cover: 100%;
    --cover-radius: 0;
    position: absolute;
    overflow: hidden;
    background: var(--idle);
    transition: opacity 200ms;
  }
  .tile > span {
    display: block;
    height: 100%;
  }
  .tile :global(.cover) {
    height: 100%;
    aspect-ratio: auto;
  }
  .faint {
    opacity: 0.13;
  }

  .periods {
    display: flex;
    align-items: flex-end;
    gap: 4px;
    margin-inline: var(--inset);
  }
  .periods button {
    display: flex;
    flex: none;
    flex-direction: column;
    align-items: center;
    justify-content: flex-end;
    min-height: 216px;
  }
  .periods b {
    padding-bottom: 4px;
    color: var(--muted);
    font-size: 13px;
    font-weight: 500;
  }
  .label {
    align-self: stretch;
    height: 32px;
    border-bottom: 2px solid transparent;
    color: var(--muted);
    font-size: 13px;
    line-height: 30px;
    text-align: center;
    white-space: nowrap;
  }
  .periods .on b,
  .periods .on .label {
    color: var(--text);
  }
  .periods .on .label {
    border-color: var(--accent);
  }
  .period {
    display: flex;
    align-items: baseline;
    gap: 12px;
    padding: 16px var(--inset) 4px;
  }
  .period b {
    flex: 1;
    font-size: 17px;
    font-weight: 500;
  }

  .song {
    display: flex;
    align-items: center;
    padding-inline-end: 4px;
  }
  .song.on {
    background: var(--soft);
  }
  .song:not(.on):hover {
    background: var(--hover);
  }
  .song button:first-child {
    display: flex;
    flex: 1;
    align-items: center;
    gap: 12px;
    min-height: 52px;
    padding-block: 4px;
    padding-inline-start: var(--inset);
  }
  .artist {
    display: block;
    width: 100%;
    padding: 10px var(--inset);
  }
  .artist .line {
    display: flex;
    align-items: baseline;
    gap: 12px;
    margin-bottom: 7px;
  }
  .artist b {
    flex: 1;
    font-size: 16px;
    font-weight: 500;
  }
  .artist[aria-expanded='true'] b {
    color: var(--accent);
  }
  .more {
    padding-inline: var(--inset);
  }

  @media (min-width: 1160px) {
    .stats {
      --picture: 480px;
    }
    .behind {
      right: auto;
      width: var(--column);
    }
    .columns {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>

<script lang="ts">
  import { formatSeconds } from '../lib/format';

  interface Props {
    peaks: number[] | null;
    currentTime: number;
    duration: number;
    onSeek: (sec: number) => void;
    /** Position under the pointer while dragging, null afterwards. */
    onScrub?: (sec: number | null) => void;
  }

  const BAR_WIDTH = 2.5;
  const BAR_GAP = 1.5;
  const COLOR_FADE_MS = 650;

  let { peaks, currentTime, duration, onSeek, onScrub }: Props = $props();
  let canvasEl: HTMLCanvasElement | null = $state(null);
  let hoverRatio = $state<number | null>(null);
  let dragging = $state(false);
  let dragRatio = $state<number | null>(null);
  let redraw = $state(0);

  const progress = $derived(
    dragging && dragRatio !== null
      ? dragRatio
      : duration > 0
        ? Math.max(0, Math.min(1, currentTime / duration))
        : 0,
  );

  $effect(() => {
    const canvas = canvasEl;
    if (!canvas || typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(() => {
      redraw += 1;
    });
    ro.observe(canvas);
    return () => ro.disconnect();
  });

  // The canvas reads its colors from CSS variables. They change with theme and cover, slowly.
  $effect(() => {
    let frame = 0;
    const observer = new MutationObserver(() => {
      cancelAnimationFrame(frame);
      const until = performance.now() + COLOR_FADE_MS;
      const step = () => {
        redraw += 1;
        if (performance.now() < until) frame = requestAnimationFrame(step);
      };
      step();
    });
    observer.observe(document.documentElement, { attributeFilter: ['style', 'data-theme'] });
    return () => {
      cancelAnimationFrame(frame);
      observer.disconnect();
    };
  });

  $effect(() => {
    const canvas = canvasEl;
    void redraw;
    if (!canvas) return;
    const dpr = window.devicePixelRatio || 1;
    const width = canvas.clientWidth || 320;
    const height = canvas.clientHeight || 32;
    if (canvas.width !== Math.round(width * dpr) || canvas.height !== Math.round(height * dpr)) {
      canvas.width = Math.round(width * dpr);
      canvas.height = Math.round(height * dpr);
    }

    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, width, height);

    const styles = getComputedStyle(document.documentElement);
    const played = styles.getPropertyValue('--accent');
    const idle = styles.getPropertyValue('--idle');
    const hovered = styles.getPropertyValue('--muted');
    const bars = Math.floor((width + BAR_GAP) / (BAR_WIDTH + BAR_GAP));

    for (let i = 0; i < bars; i++) {
      const ratio = (i + 0.5) / bars;
      const h = Math.max(2, peakAt(i, bars) * height * 0.96);
      if (ratio <= progress) ctx.fillStyle = played;
      else ctx.fillStyle = hoverRatio !== null && ratio <= hoverRatio ? hovered : idle;
      ctx.fillRect(i * (BAR_WIDTH + BAR_GAP), (height - h) / 2, BAR_WIDTH, h);
    }
  });

  /** The highest peak in the share of one bar. */
  function peakAt(bar: number, bars: number): number {
    if (!peaks || peaks.length === 0) return 0.25;
    const from = Math.floor((bar / bars) * peaks.length);
    const to = Math.max(from + 1, Math.floor(((bar + 1) / bars) * peaks.length));
    return Math.min(1, Math.max(...peaks.slice(from, to)));
  }

  function ratioFromEvent(e: PointerEvent): number {
    if (!canvasEl) return 0;
    const rect = canvasEl.getBoundingClientRect();
    if (rect.width <= 0) return 0;
    return Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  }

  function handleKeydown(e: KeyboardEvent) {
    const step = { ArrowLeft: -5, ArrowDown: -5, ArrowRight: 5, ArrowUp: 5 }[e.key];
    if (!step || duration <= 0) return;
    e.preventDefault();
    onSeek(Math.max(0, Math.min(duration, currentTime + step)));
  }

  function handlePointerDown(e: PointerEvent) {
    if (e.button !== 0 || duration <= 0) return;
    const ratio = ratioFromEvent(e);
    dragging = true;
    dragRatio = ratio;
    onScrub?.(ratio * duration);
    try {
      canvasEl?.setPointerCapture(e.pointerId);
    } catch {
      // ignore if capture unsupported
    }
  }

  function handlePointerMove(e: PointerEvent) {
    const ratio = ratioFromEvent(e);
    hoverRatio = ratio;
    if (dragging && duration > 0) {
      dragRatio = ratio;
      onScrub?.(ratio * duration);
    }
  }

  // Seeks once, on release; every seek is a new range request.
  function finishDrag(e: PointerEvent) {
    if (!dragging) return;
    if (duration > 0 && e.type === 'pointerup') onSeek(ratioFromEvent(e) * duration);
    dragging = false;
    dragRatio = null;
    onScrub?.(null);
    try {
      canvasEl?.releasePointerCapture(e.pointerId);
    } catch {
      // ignore
    }
  }
</script>

<canvas
  bind:this={canvasEl}
  class="wave"
  onkeydown={handleKeydown}
  onpointerdown={handlePointerDown}
  onpointermove={handlePointerMove}
  onpointerup={finishDrag}
  onpointercancel={finishDrag}
  onpointerleave={() => {
    if (!dragging) hoverRatio = null;
  }}
  role="slider"
  tabindex="0"
  aria-label="Position"
  aria-valuemin={0}
  aria-valuemax={Math.round(duration)}
  aria-valuenow={Math.round(progress * duration)}
  aria-valuetext={formatSeconds(progress * duration)}
></canvas>

<style>
  .wave {
    width: 100%;
    height: 56px;
    cursor: pointer;
    display: block;
    touch-action: none;
  }
</style>

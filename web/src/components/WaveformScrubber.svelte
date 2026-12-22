<script lang="ts">
  interface Props {
    peaks: number[] | null;
    currentTime: number;
    duration: number;
    onSeek: (sec: number) => void;
  }

  let { peaks, currentTime, duration, onSeek }: Props = $props();
  let canvasEl: HTMLCanvasElement | null = $state(null);
  let hoverRatio = $state<number | null>(null);
  let dragging = $state(false);
  let dragRatio = $state<number | null>(null);
  let sizeTick = $state(0);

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
      sizeTick += 1;
    });
    ro.observe(canvas);
    return () => ro.disconnect();
  });

  $effect(() => {
    const canvas = canvasEl;
    void sizeTick;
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

    const bars = peaks && peaks.length > 0 ? peaks : Array.from({ length: 80 }, () => 0.25);
    const styles = getComputedStyle(document.documentElement);
    const accent = styles.getPropertyValue('--accent').trim() || '#4cc9f0';
    const inactive = styles.getPropertyValue('--wave-inactive').trim() || 'rgba(255, 255, 255, 0.18)';
    const hoverColor = styles.getPropertyValue('--wave-hover').trim() || 'rgba(255, 255, 255, 0.45)';
    const gap = 1.5;
    const barW = Math.max(1.5, (width - gap * (bars.length - 1)) / bars.length);

    for (let i = 0; i < bars.length; i++) {
      const ratio = (i + 0.5) / bars.length;
      const amp = Math.max(0.1, Math.min(1, bars[i]));
      const h = Math.max(3, amp * (height - 4));
      const x = i * (barW + gap);
      const y = (height - h) / 2;

      if (ratio <= progress) {
        ctx.fillStyle = accent;
      } else if (hoverRatio !== null && ratio <= hoverRatio) {
        ctx.fillStyle = hoverColor;
      } else {
        ctx.fillStyle = inactive;
      }
      ctx.beginPath();
      ctx.roundRect(x, y, barW, h, 2);
      ctx.fill();
    }
  });

  function ratioFromEvent(e: PointerEvent): number {
    if (!canvasEl) return 0;
    const rect = canvasEl.getBoundingClientRect();
    if (rect.width <= 0) return 0;
    return Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  }

  function handlePointerDown(e: PointerEvent) {
    if (duration <= 0) return;
    const ratio = ratioFromEvent(e);
    dragging = true;
    dragRatio = ratio;
    try {
      canvasEl?.setPointerCapture(e.pointerId);
    } catch {
      // ignore if capture unsupported
    }
    onSeek(ratio * duration);
  }

  function handlePointerMove(e: PointerEvent) {
    const ratio = ratioFromEvent(e);
    hoverRatio = ratio;
    if (dragging && duration > 0) {
      dragRatio = ratio;
      onSeek(ratio * duration);
    }
  }

  function finishDrag(e: PointerEvent) {
    if (!dragging) return;
    if (duration > 0) {
      const ratio = ratioFromEvent(e);
      onSeek(ratio * duration);
    }
    dragging = false;
    dragRatio = null;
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
  onpointerdown={handlePointerDown}
  onpointermove={handlePointerMove}
  onpointerup={finishDrag}
  onpointercancel={finishDrag}
  onpointerleave={() => {
    if (!dragging) hoverRatio = null;
  }}
  aria-label="Waveform seek bar"
></canvas>

<style>
  .wave {
    width: 100%;
    height: 30px;
    cursor: pointer;
    display: block;
    touch-action: none;
  }
</style>

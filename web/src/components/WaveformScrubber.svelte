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

  const progress = $derived(duration > 0 ? Math.max(0, Math.min(1, currentTime / duration)) : 0);

  $effect(() => {
    const canvas = canvasEl;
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
    const accent = getComputedStyle(document.documentElement).getPropertyValue('--accent').trim() || '#4cc9f0';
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
        ctx.fillStyle = 'rgba(255, 255, 255, 0.45)';
      } else {
        ctx.fillStyle = 'rgba(255, 255, 255, 0.16)';
      }
      ctx.beginPath();
      ctx.roundRect(x, y, barW, h, 2);
      ctx.fill();
    }
  });

  function ratioFromEvent(e: PointerEvent): number {
    if (!canvasEl) return 0;
    const rect = canvasEl.getBoundingClientRect();
    return Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  }

  function handlePointerDown(e: PointerEvent) {
    if (duration <= 0) return;
    onSeek(ratioFromEvent(e) * duration);
  }
</script>

<canvas
  bind:this={canvasEl}
  class="wave"
  onpointerdown={handlePointerDown}
  onpointermove={(e) => { hoverRatio = ratioFromEvent(e); }}
  onpointerleave={() => { hoverRatio = null; }}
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

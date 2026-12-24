<script lang="ts">
  interface Props {
    value: number;
    min: number;
    max: number;
    step: number;
    label: string;
    vertical?: boolean;
    onInput: (value: number) => void;
  }

  let { value, min, max, step, label, vertical = false, onInput }: Props = $props();
</script>

<input
  type="range"
  class={{ vertical }}
  style:--part={(value - min) / (max - min)}
  {min}
  {max}
  {step}
  aria-label={label}
  {value}
  oninput={(e) => onInput(Number(e.currentTarget.value))}
/>

<style>
  input {
    --at: calc(8px + var(--part) * (100% - 16px));
    --track: linear-gradient(to right, var(--accent) var(--at), var(--idle) var(--at));
    width: 100%;
    height: 28px;
    margin: 0;
    appearance: none;
    background: none;
    cursor: pointer;
  }
  .vertical {
    --track: linear-gradient(to top, var(--accent) var(--at), var(--idle) var(--at));
    height: 110px;
    direction: rtl;
    writing-mode: vertical-lr;
  }
  @media (max-width: 860px) {
    input:not(.vertical) {
      height: 44px;
    }
  }
  input::-webkit-slider-runnable-track {
    block-size: 4px;
    background: var(--track);
    border-radius: 2px;
  }
  input::-moz-range-track {
    block-size: 4px;
    background: var(--track);
    border-radius: 2px;
  }
  input::-webkit-slider-thumb {
    width: 16px;
    height: 16px;
    margin-block-start: -6px;
    appearance: none;
    background: var(--accent);
    border-radius: 50%;
  }
  input::-moz-range-thumb {
    width: 16px;
    height: 16px;
    background: var(--accent);
    border: 0;
    border-radius: 50%;
  }
</style>

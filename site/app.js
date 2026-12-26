(() => {
  const EQ_FREQS = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000];

  const EQ_PRESETS = {
    Flat:       { db: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0],           pct: [50, 50, 50, 50, 50, 50, 50, 50, 50, 50] },
    'Bass Boost': { db: [7, 6, 4, 1.5, 0, -0.5, 0.5, 1, 1.5, 1], pct: [84, 78, 68, 56, 50, 48, 52, 54, 56, 54] },
    Vocal:      { db: [-3, -2, 0, 3, 6, 7, 4.5, 1.5, -1, -1.5], pct: [38, 42, 50, 62, 74, 78, 68, 56, 46, 44] },
    Treble:     { db: [-1, -0.5, 0, 0.5, 1.5, 3, 5.5, 7.5, 8.5, 8], pct: [46, 48, 50, 52, 56, 62, 72, 82, 86, 84] },
    Acoustic:   { db: [3, 2, 1, 0, 1.5, 3, 4, 3, 2, 1],         pct: [62, 58, 54, 50, 56, 62, 66, 62, 58, 54] },
  };

  const mtof = (m) => 440 * Math.pow(2, (m - 69) / 12);

  const TRACKS = [
    {
      title: 'Substation 04',
      artist: 'K. Watanabe',
      album: 'Nightline',
      format: 'OPUS',
      duration: 214,
      lufs: '-13.8 LUFS · -0.2 dB',
      accentDark: '#4cc9f0',
      rgbDark: '76, 201, 240',
      accentLight: '#0284c7',
      rgbLight: '2, 132, 199',
      coverBg: 'linear-gradient(135deg, #0b2447 0%, #19376d 50%, #3b9ec4 100%)',
      artSvg: `<svg viewBox="0 0 40 40" xmlns="http://www.w3.org/2000/svg"><rect width="40" height="40" fill="#102542"/><circle cx="20" cy="20" r="13" fill="none" stroke="#4cc9f0" stroke-width="2"/><circle cx="20" cy="20" r="6" fill="none" stroke="#f2f4f8" stroke-width="1.2"/><circle cx="20" cy="20" r="2" fill="#4cc9f0"/></svg>`,
      bpm: 112,
      kick:  [1,0,0,0, 0,0,1,0, 1,0,0,0, 0,0,1,0],
      snare: [0,0,0,0, 1,0,0,0, 0,0,0,0, 1,0,0,1],
      hat:   [1,0,1,1, 1,0,1,0, 1,0,1,1, 1,0,1,1],
      bass:  [41,0,41,0, 0,0,44,0, 48,0,0,46, 44,0,41,0],
      lead:  [65,0,68,72, 0,70,68,0, 63,0,67,70, 0,68,65,0],
      chords: [
        { step: 0, notes: [53, 56, 60, 63, 67] },
        { step: 8, notes: [51, 55, 58, 62, 65] },
      ],
      lyrics: [
        'Headlights blur along the wet glass',
        'Last train rolling out past midnight',
        'Streetlamps flicker through the overpass',
        'Static fading into amber light',
        'Hold the rhythm till the station clears',
        'Every echo quiet on the platform',
      ],
    },
    {
      title: 'Phosphor Tape',
      artist: 'H. Nishimura',
      album: 'Static Bloom',
      format: 'FLAC',
      duration: 196,
      lufs: '-9.4 LUFS · -4.6 dB',
      accentDark: '#fb7185',
      rgbDark: '251, 113, 133',
      accentLight: '#e11d48',
      rgbLight: '225, 29, 72',
      coverBg: 'linear-gradient(135deg, #3b0a18 0%, #801336 52%, #e04f6c 100%)',
      artSvg: `<svg viewBox="0 0 40 40" xmlns="http://www.w3.org/2000/svg"><rect width="40" height="40" fill="#2e0d18"/><path d="M0 29 L40 9 L40 40 L0 40 Z" fill="#fb7185"/><line x1="6" y1="11" x2="23" y2="11" stroke="#f2f4f8" stroke-width="2"/></svg>`,
      bpm: 124,
      kick:  [1,0,0,0, 0,0,0,1, 0,0,1,0, 0,0,0,0],
      snare: [0,0,0,0, 1,0,0,0, 0,0,0,0, 1,0,0,0],
      hat:   [1,1,1,0, 1,1,1,1, 1,0,1,1, 1,1,1,0],
      bass:  [38,0,0,41, 0,45,0,38, 43,0,0,45, 0,41,0,40],
      lead:  [69,72,0,74, 0,72,69,0, 67,69,0,72, 74,0,69,0],
      chords: [
        { step: 0, notes: [50, 53, 57, 60, 64] },
        { step: 6, notes: [48, 52, 55, 59, 62] },
        { step: 12, notes: [46, 50, 53, 57, 60] },
      ],
      lyrics: [
        'Tape hiss warming up the empty room',
        'Neon spilling down the concrete stairs',
        'Bassline humming through the floorboards',
        'Half past two and nobody cares',
        'Turn the dial till the room goes still',
        'Carry that chord all the way home',
      ],
    },
    {
      title: 'Brass & Concrete',
      artist: 'Trio 77',
      album: 'Analog Sessions',
      format: 'OPUS',
      duration: 248,
      lufs: '-16.2 LUFS · +2.2 dB',
      accentDark: '#f59e0b',
      rgbDark: '245, 158, 11',
      accentLight: '#d97706',
      rgbLight: '217, 119, 6',
      coverBg: 'linear-gradient(135deg, #3b1d06 0%, #92400e 52%, #d98216 100%)',
      artSvg: `<svg viewBox="0 0 40 40" xmlns="http://www.w3.org/2000/svg"><rect width="40" height="40" fill="#23190c"/><rect x="6" y="6" width="12" height="28" fill="#f59e0b"/><rect x="22" y="6" width="12" height="12" fill="#f2f4f8"/><rect x="22" y="22" width="12" height="12" fill="none" stroke="#f59e0b" stroke-width="1.6"/></svg>`,
      bpm: 92,
      kick:  [1,0,0,0, 0,0,0,1, 1,0,0,0, 0,1,0,0],
      snare: [0,0,0,0, 1,0,0,0, 0,0,0,0, 1,0,0,0],
      hat:   [1,0,1,0, 1,0,1,1, 1,0,1,0, 1,0,1,0],
      bass:  [48,0,0,50, 52,0,0,47, 45,0,0,48, 50,0,43,0],
      lead:  [71,0,72,0, 76,74,0,71, 69,0,72,0, 74,0,71,0],
      chords: [
        { step: 0, notes: [48, 52, 55, 59, 62] },
        { step: 8, notes: [45, 48, 52, 55, 59] },
      ],
      lyrics: [
        'Late sun falling across studio wood',
        'Brushed snare tapping on the window sill',
        'Coffee cooling by the open sleeve',
        'Warm chords hanging in the afternoon',
        'Nothing rushing on the second side',
        'Let the needle drift into the groove',
      ],
    },
    {
      title: 'Signal Floor',
      artist: 'M. Kagawa',
      album: 'Signal / Noise',
      format: 'FLAC',
      duration: 231,
      lufs: '-14.0 LUFS · 0.0 dB',
      accentDark: '#34d399',
      rgbDark: '52, 211, 153',
      accentLight: '#059669',
      rgbLight: '5, 150, 105',
      coverBg: 'linear-gradient(135deg, #052e2b 0%, #065f46 52%, #1ea67a 100%)',
      artSvg: `<svg viewBox="0 0 40 40" xmlns="http://www.w3.org/2000/svg"><rect width="40" height="40" fill="#0b241d"/><rect x="6" y="21" width="4" height="12" rx="1" fill="#f2f4f8"/><rect x="13" y="12" width="4" height="21" rx="1" fill="#34d399"/><rect x="20" y="7" width="4" height="26" rx="1" fill="#f2f4f8"/><rect x="27" y="15" width="4" height="18" rx="1" fill="#34d399"/><rect x="34" y="20" width="3" height="13" rx="1" fill="#f2f4f8"/></svg>`,
      bpm: 118,
      kick:  [1,0,0,0, 1,0,0,0, 1,0,0,0, 1,0,0,0],
      snare: [0,0,0,0, 0,0,1,0, 0,0,0,0, 0,0,1,0],
      hat:   [0,0,1,0, 0,0,1,0, 0,0,1,0, 0,1,1,0],
      bass:  [40,40,0,40, 43,0,45,0, 40,40,0,40, 47,0,45,0],
      lead:  [64,67,71,76, 71,67,64,71, 62,67,71,74, 71,67,66,64],
      chords: [
        { step: 0, notes: [52, 55, 59, 62] },
        { step: 8, notes: [50, 55, 59, 62] },
      ],
      lyrics: [
        'Silver skyline in the rear view mirror',
        'Pulse runs steady down the empty lane',
        'Cold air rising off the river bridge',
        'Every signal cutting through the rain',
        'Keep the lights low on the dashboard',
        'Miles of highway left before the dawn',
      ],
    },
  ];

  function makePeaks(seed) {
    const out = [];
    let s = seed * 9301 + 49297;
    for (let i = 0; i < 96; i++) {
      s = (s * 9301 + 49297) % 233280;
      const base = s / 233280;
      const contour = 0.32 + 0.56 * Math.sin((i / 96) * Math.PI) * (0.65 + 0.35 * Math.cos(i * 0.42 + seed));
      out.push(Math.max(0.14, Math.min(1, base * 0.52 + contour * 0.6)));
    }
    return out;
  }

  const PEAKS = TRACKS.map((_, i) => makePeaks(i + 1));

  const STORAGE_KEY = 'onritsu.site.v1';

  function loadSavedState() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return null;
      return JSON.parse(raw);
    } catch {
      return null;
    }
  }

  const saved = loadSavedState();
  let activeIdx = Number.isInteger(saved?.trackIdx) && saved.trackIdx >= 0 && saved.trackIdx < TRACKS.length
    ? saved.trackIdx
    : 0;
  const motionQuery = window.matchMedia('(prefers-reduced-motion: reduce)');
  let playing = !motionQuery.matches;
  let progress = typeof saved?.progress === 'number' && saved.progress >= 0 && saved.progress < 0.99
    ? saved.progress
    : 0;
  let hoverRatio = null;
  let speed = typeof saved?.speed === 'number' && saved.speed >= 0.5 && saved.speed <= 2.0
    ? saved.speed
    : 1.0;
  let theme = document.documentElement.dataset.theme === 'light' ? 'light' : 'dark';
  let activePreset = typeof saved?.eqPreset === 'string' && (saved.eqPreset === '' || EQ_PRESETS[saved.eqPreset])
    ? saved.eqPreset
    : 'Bass Boost';
  let eqDb = Array.isArray(saved?.eqDb) && saved.eqDb.length === 10
    ? saved.eqDb.map(Number)
    : [...(EQ_PRESETS[activePreset] || EQ_PRESETS['Bass Boost']).db];
  let eqTarget = Array.isArray(saved?.eqTarget) && saved.eqTarget.length === 10
    ? saved.eqTarget.map(Number)
    : [...(EQ_PRESETS[activePreset] || EQ_PRESETS['Bass Boost']).pct];

  function saveState() {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify({
        trackIdx: activeIdx,
        progress: Number(progress.toFixed(4)),
        speed,
        theme,
        eqPreset: activePreset,
        eqDb,
        eqTarget,
      }));
    } catch {
      // ignore storage errors
    }
  }

  const SVG_PLAY = `<svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>`;
  const SVG_PAUSE = `<svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M6 5h4v14H6zm8 0h4v14h-4z"/></svg>`;
  const SVG_VOL_OFF = `<polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5"></polygon><line x1="23" y1="9" x2="17" y2="15"></line><line x1="17" y1="9" x2="23" y2="15"></line>`;
  const SVG_VOL_ON = `<polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5"></polygon><path d="M15.54 8.46a5 5 0 0 1 0 7.07"></path><path d="M19.07 4.93a10 10 0 0 1 0 14.14"></path>`;

  // --- Real Web Audio Synthesizer + Live 10-Band EQ ---
  let audioEnabled = false;
  let audioCtx = null;
  let masterBus = null;
  let eqFilters = [];
  let noiseBuf = null;
  let seqTimer = null;
  let seqStep = 0;
  let nextStepTime = 0;

  function initAudioEngine() {
    if (audioCtx) return true;
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return false;
    audioCtx = new AC();
    masterBus = audioCtx.createGain();
    masterBus.gain.value = 0.9;

    eqFilters = EQ_FREQS.map((freq, idx) => {
      const f = audioCtx.createBiquadFilter();
      f.type = idx === 0 ? 'lowshelf' : idx === EQ_FREQS.length - 1 ? 'highshelf' : 'peaking';
      f.frequency.value = freq;
      f.Q.value = 1.2;
      f.gain.value = eqDb[idx];
      return f;
    });

    const comp = audioCtx.createDynamicsCompressor();
    comp.threshold.value = -14;
    comp.knee.value = 18;
    comp.ratio.value = 4;

    const outGain = audioCtx.createGain();
    outGain.gain.value = 0.34;

    let node = masterBus;
    for (const f of eqFilters) {
      node.connect(f);
      node = f;
    }
    node.connect(comp);
    comp.connect(outGain);
    outGain.connect(audioCtx.destination);

    const len = Math.floor(audioCtx.sampleRate * 0.25);
    noiseBuf = audioCtx.createBuffer(1, len, audioCtx.sampleRate);
    const data = noiseBuf.getChannelData(0);
    for (let i = 0; i < len; i++) data[i] = Math.random() * 2 - 1;
    return true;
  }

  function applyEqToAudio() {
    if (!audioCtx || eqFilters.length === 0) return;
    const now = audioCtx.currentTime;
    eqFilters.forEach((f, i) => f.gain.setTargetAtTime(eqDb[i], now, 0.04));
  }

  function trigKick(t) {
    const osc = audioCtx.createOscillator();
    const g = audioCtx.createGain();
    osc.type = 'sine';
    osc.frequency.setValueAtTime(132, t);
    osc.frequency.exponentialRampToValueAtTime(42, t + 0.12);
    g.gain.setValueAtTime(0.68, t);
    g.gain.exponentialRampToValueAtTime(0.001, t + 0.24);
    osc.connect(g);
    g.connect(masterBus);
    osc.start(t);
    osc.stop(t + 0.26);
  }

  function trigSnare(t) {
    const src = audioCtx.createBufferSource();
    src.buffer = noiseBuf;
    const bp = audioCtx.createBiquadFilter();
    bp.type = 'bandpass';
    bp.frequency.value = 1850;
    bp.Q.value = 0.9;
    const g = audioCtx.createGain();
    g.gain.setValueAtTime(0.22, t);
    g.gain.exponentialRampToValueAtTime(0.001, t + 0.14);
    src.connect(bp);
    bp.connect(g);
    g.connect(masterBus);
    src.start(t);
    src.stop(t + 0.16);

    const tone = audioCtx.createOscillator();
    const tg = audioCtx.createGain();
    tone.type = 'triangle';
    tone.frequency.setValueAtTime(195, t);
    tone.frequency.exponentialRampToValueAtTime(115, t + 0.07);
    tg.gain.setValueAtTime(0.18, t);
    tg.gain.exponentialRampToValueAtTime(0.001, t + 0.09);
    tone.connect(tg);
    tg.connect(masterBus);
    tone.start(t);
    tone.stop(t + 0.1);
  }

  function trigHat(t, accent) {
    const src = audioCtx.createBufferSource();
    src.buffer = noiseBuf;
    const hp = audioCtx.createBiquadFilter();
    hp.type = 'highpass';
    hp.frequency.value = 7800;
    const g = audioCtx.createGain();
    g.gain.setValueAtTime(accent ? 0.11 : 0.06, t);
    g.gain.exponentialRampToValueAtTime(0.001, t + (accent ? 0.065 : 0.04));
    src.connect(hp);
    hp.connect(g);
    g.connect(masterBus);
    src.start(t);
    src.stop(t + 0.08);
  }

  function trigBass(t, midi, dur) {
    const osc = audioCtx.createOscillator();
    const lp = audioCtx.createBiquadFilter();
    const g = audioCtx.createGain();
    osc.type = 'sawtooth';
    osc.frequency.setValueAtTime(mtof(midi), t);
    lp.type = 'lowpass';
    lp.frequency.setValueAtTime(420, t);
    lp.frequency.exponentialRampToValueAtTime(160, t + dur);
    g.gain.setValueAtTime(0.001, t);
    g.gain.linearRampToValueAtTime(0.28, t + 0.012);
    g.gain.exponentialRampToValueAtTime(0.001, t + dur);
    osc.connect(lp);
    lp.connect(g);
    g.connect(masterBus);
    osc.start(t);
    osc.stop(t + dur + 0.02);
  }

  function trigLead(t, midi, dur) {
    const osc = audioCtx.createOscillator();
    const lp = audioCtx.createBiquadFilter();
    const g = audioCtx.createGain();
    osc.type = 'triangle';
    osc.frequency.setValueAtTime(mtof(midi), t);
    lp.type = 'lowpass';
    lp.frequency.setValueAtTime(2400, t);
    lp.frequency.exponentialRampToValueAtTime(680, t + dur);
    g.gain.setValueAtTime(0.001, t);
    g.gain.linearRampToValueAtTime(0.14, t + 0.01);
    g.gain.exponentialRampToValueAtTime(0.001, t + dur);
    osc.connect(lp);
    lp.connect(g);
    g.connect(masterBus);
    osc.start(t);
    osc.stop(t + dur + 0.02);
  }

  function trigChord(t, notes, dur) {
    const lp = audioCtx.createBiquadFilter();
    lp.type = 'lowpass';
    lp.frequency.setValueAtTime(1650, t);
    lp.frequency.exponentialRampToValueAtTime(620, t + dur);
    const g = audioCtx.createGain();
    g.gain.setValueAtTime(0.001, t);
    g.gain.linearRampToValueAtTime(0.11, t + 0.03);
    g.gain.exponentialRampToValueAtTime(0.001, t + dur);
    lp.connect(g);
    g.connect(masterBus);
    for (const m of notes) {
      const o = audioCtx.createOscillator();
      o.type = 'sine';
      o.frequency.setValueAtTime(mtof(m), t);
      o.connect(lp);
      o.start(t);
      o.stop(t + dur + 0.04);
    }
  }

  function scheduleStep(step, t) {
    const tr = TRACKS[activeIdx];
    const stepDur = (60 / (tr.bpm * speed)) / 4;
    if (tr.kick[step]) trigKick(t);
    if (tr.snare[step]) trigSnare(t);
    if (tr.hat[step]) trigHat(t, step % 4 === 2);
    if (tr.bass[step]) trigBass(t, tr.bass[step], stepDur * 1.7);
    if (tr.lead[step]) trigLead(t, tr.lead[step], stepDur * 1.85);
    const chordHit = tr.chords.find((c) => c.step === step);
    if (chordHit) trigChord(t, chordHit.notes, stepDur * 6.5);
  }

  function schedulerTick() {
    if (!audioEnabled || !playing || !audioCtx) return;
    const tr = TRACKS[activeIdx];
    const stepDur = (60 / (tr.bpm * speed)) / 4;
    while (nextStepTime < audioCtx.currentTime + 0.14) {
      scheduleStep(seqStep, nextStepTime);
      seqStep = (seqStep + 1) % 16;
      nextStepTime += stepDur;
    }
  }

  function syncAudioPlayback() {
    if (audioEnabled && playing) {
      if (!initAudioEngine()) return;
      if (audioCtx.state === 'suspended') audioCtx.resume();
      applyEqToAudio();
      if (!seqTimer) {
        nextStepTime = audioCtx.currentTime + 0.04;
        seqTimer = setInterval(schedulerTick, 35);
      }
    } else if (seqTimer) {
      clearInterval(seqTimer);
      seqTimer = null;
    }
  }

  // --- UI ---
  const root = document.documentElement;
  const desktopWave = document.getElementById('desktop-wave');
  const phoneWave = document.getElementById('phone-wave');

  function formatTime(sec) {
    const s = Math.max(0, Math.floor(sec));
    const m = Math.floor(s / 60);
    const r = s % 60;
    return `${m}:${String(r).padStart(2, '0')}`;
  }

  function currentAccent() {
    const tr = TRACKS[activeIdx];
    return theme === 'light' ? tr.accentLight : tr.accentDark;
  }

  function applyThemeForTrack() {
    const tr = TRACKS[activeIdx];
    root.style.setProperty('--accent', theme === 'light' ? tr.accentLight : tr.accentDark);
    root.style.setProperty('--accent-rgb', theme === 'light' ? tr.rgbLight : tr.rgbDark);
  }

  function switchTrack(nextIdx) {
    activeIdx = ((nextIdx % TRACKS.length) + TRACKS.length) % TRACKS.length;
    progress = 0;
    seqStep = 0;
    playing = true;
    if (audioEnabled && audioCtx) {
      nextStepTime = audioCtx.currentTime + 0.03;
    }
    saveState();
    syncUi();
    syncAudioPlayback();
  }

  function renderTrackList() {
    const wrap = document.getElementById('demo-track-list');
    if (!wrap) return;
    wrap.innerHTML = '';
    TRACKS.forEach((tr, i) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `demo-track${i === activeIdx ? ' active' : ''}`;
      btn.innerHTML = `
        <span class="art-swatch">${tr.artSvg}</span>
        <span class="dt-meta">
          <div class="dt-title">${tr.title}</div>
          <div class="dt-sub">${tr.artist} · ${tr.album}</div>
        </span>
        <span class="dt-fmt">${tr.format}</span>
      `;
      btn.addEventListener('click', () => {
        if (i === activeIdx) {
          playing = !playing;
          saveState();
          syncUi();
          syncAudioPlayback();
        } else {
          switchTrack(i);
        }
      });
      wrap.appendChild(btn);
    });
  }

  // The covers in the features switch the demo track and with it the page's color
  const coverPicks = TRACKS.map((tr, i) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.innerHTML = tr.artSvg;
    btn.setAttribute('aria-label', tr.title);
    btn.addEventListener('click', () => { if (i !== activeIdx) switchTrack(i); });
    document.getElementById('cover-picks')?.append(btn);
    return btn;
  });

  function renderEqBars(phase = 0) {
    document.querySelectorAll('.eq-bar-fill').forEach((el, idx) => {
      const base = eqTarget[idx] || 50;
      const bounce = playing && !motionQuery.matches ? Math.sin(phase * 3.1 + idx * 0.85) * 9 + Math.cos(phase * 1.9 - idx) * 5 : 0;
      el.style.height = `${Math.max(12, Math.min(96, base + bounce))}%`;
    });
  }

  function drawWaveform(canvas, peaks, prog, hover) {
    if (!canvas) return;
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const rect = canvas.getBoundingClientRect();
    if (rect.width === 0 || rect.height === 0) return;
    const w = Math.round(rect.width * dpr);
    const h = Math.round(rect.height * dpr);
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    const ctx = canvas.getContext('2d');
    ctx.clearRect(0, 0, w, h);

    const style = getComputedStyle(root);
    const inactive = style.getPropertyValue('--wave-inactive').trim() || 'rgba(255,255,255,0.17)';
    const hoverCol = style.getPropertyValue('--wave-hover').trim() || 'rgba(255,255,255,0.44)';
    const accent = currentAccent();
    const count = peaks.length;
    const gap = Math.max(1.5 * dpr, w / (count * 3.4));
    const barW = Math.max(1.5 * dpr, (w - gap * (count - 1)) / count);
    for (let i = 0; i < count; i++) {
      const ratio = (i + 0.5) / count;
      const bh = Math.max(4 * dpr, peaks[i] * (h - 4 * dpr));
      const x = i * (barW + gap);
      const y = (h - bh) / 2;
      if (ratio <= prog) ctx.fillStyle = accent;
      else if (hover !== null && ratio <= hover) ctx.fillStyle = hoverCol;
      else ctx.fillStyle = inactive;
      ctx.beginPath();
      ctx.roundRect(x, y, barW, bh, 2 * dpr);
      ctx.fill();
    }
  }

  function updatePlaybackFrame(phase) {
    const tr = TRACKS[activeIdx];
    const curEl = document.getElementById('wave-cur');
    if (curEl) curEl.textContent = formatTime((hoverRatio ?? progress) * tr.duration);

    drawWaveform(desktopWave, PEAKS[activeIdx], progress, hoverRatio);
    drawWaveform(phoneWave, PEAKS[activeIdx].filter((_, i) => i % 2 === 0), progress, hoverRatio);
    renderEqBars(phase);

    const lyricsBox = document.getElementById('phone-lyrics');
    if (lyricsBox) {
      const lines = tr.lyrics;
      const elapsedSec = progress * tr.duration;
      const idx = Math.floor((elapsedSec % (lines.length * 4)) / 4) % lines.length;
      const start = Math.max(0, Math.min(lines.length - 3, idx - 1));
      const slice = lines.slice(start, start + 3);
      lyricsBox.innerHTML = slice
        .map((line, off) => `<div class="lyric-row${start + off === idx ? ' active' : ''}">${line}</div>`)
        .join('');
    }
  }

  function syncUi() {
    const tr = TRACKS[activeIdx];
    applyThemeForTrack();
    renderTrackList();
    coverPicks.forEach((btn, i) => btn.setAttribute('aria-pressed', String(i === activeIdx)));

    [document.getElementById('desktop-play'), document.getElementById('phone-play')].forEach((b) => {
      if (b) b.innerHTML = playing ? SVG_PAUSE : SVG_PLAY;
    });

    const gainEl = document.getElementById('eq-gain-readout');
    if (gainEl) gainEl.textContent = tr.lufs;

    const pCover = document.getElementById('phone-cover');
    if (pCover) pCover.style.background = tr.coverBg;
    const pTitle = document.getElementById('phone-title');
    if (pTitle) pTitle.textContent = tr.title;
    const pArtist = document.getElementById('phone-artist');
    if (pArtist) pArtist.textContent = `${tr.artist} · ${tr.format}`;

    const durEl = document.getElementById('wave-dur');
    if (durEl) durEl.textContent = formatTime(tr.duration);

    const spdBtn = document.getElementById('speed-btn');
    if (spdBtn) spdBtn.textContent = `${parseFloat(speed.toFixed(2))}x`;

    const soundBtn = document.getElementById('sound-btn');
    const soundIcon = document.getElementById('sound-icon');
    const soundLabel = document.getElementById('sound-label');
    if (soundBtn) soundBtn.classList.toggle('on', audioEnabled);
    if (soundIcon) soundIcon.innerHTML = audioEnabled ? SVG_VOL_ON : SVG_VOL_OFF;
    if (soundLabel) soundLabel.textContent = audioEnabled ? 'Sound on' : 'Sound off';

    updatePlaybackFrame(performance.now() / 1000);
    syncMotion();
  }

  function bindWaveScrub(canvas) {
    if (!canvas) return;
    let dragging = false;
    const ratioFor = (clientX) => {
      const rect = canvas.getBoundingClientRect();
      if (rect.width <= 0) return progress;
      return Math.max(0, Math.min(0.995, (clientX - rect.left) / rect.width));
    };
    canvas.addEventListener('pointerdown', (e) => {
      dragging = true;
      canvas.setPointerCapture(e.pointerId);
      progress = ratioFor(e.clientX);
      seqStep = Math.floor((progress * TRACKS[activeIdx].duration * TRACKS[activeIdx].bpm) / 15) % 16;
      saveState();
      updatePlaybackFrame(performance.now() / 1000);
    });
    canvas.addEventListener('pointermove', (e) => {
      const r = ratioFor(e.clientX);
      hoverRatio = r;
      if (dragging) {
        progress = r;
        seqStep = Math.floor((progress * TRACKS[activeIdx].duration * TRACKS[activeIdx].bpm) / 15) % 16;
      }
      updatePlaybackFrame(performance.now() / 1000);
    });
    canvas.addEventListener('pointerup', () => {
      if (dragging) saveState();
      dragging = false;
    });
    canvas.addEventListener('pointercancel', () => { dragging = false; });
    canvas.addEventListener('pointerleave', () => {
      hoverRatio = null;
      if (!dragging) updatePlaybackFrame(performance.now() / 1000);
    });
  }

  bindWaveScrub(desktopWave);
  bindWaveScrub(phoneWave);

  document.getElementById('desktop-play')?.addEventListener('click', () => {
    playing = !playing;
    syncUi();
    syncAudioPlayback();
  });
  document.getElementById('phone-play')?.addEventListener('click', () => {
    playing = !playing;
    syncUi();
    syncAudioPlayback();
  });
  document.getElementById('phone-prev')?.addEventListener('click', () => {
    if (progress * TRACKS[activeIdx].duration > 3) {
      progress = 0;
      seqStep = 0;
      if (audioEnabled && audioCtx) nextStepTime = audioCtx.currentTime + 0.03;
      saveState();
      syncUi();
    } else {
      switchTrack(activeIdx - 1);
    }
  });
  document.getElementById('phone-next')?.addEventListener('click', () => {
    switchTrack(activeIdx + 1);
  });

  const SPEEDS = [1.0, 1.25, 1.5, 2.0, 0.5, 0.75];
  document.getElementById('speed-btn')?.addEventListener('click', () => {
    speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.length];
    if (audioEnabled && audioCtx) {
      const stepDur = (60 / (TRACKS[activeIdx].bpm * speed)) / 4;
      nextStepTime = Math.min(nextStepTime, audioCtx.currentTime + stepDur);
    }
    saveState();
    syncUi();
  });

  document.getElementById('sound-btn')?.addEventListener('click', () => {
    audioEnabled = !audioEnabled;
    if (audioEnabled && !playing) playing = true;
    syncUi();
    syncAudioPlayback();
  });

  document.querySelectorAll('.eq-chip').forEach((chip) => {
    chip.classList.toggle('active', chip.dataset.preset === activePreset);
    chip.addEventListener('click', () => {
      const name = chip.dataset.preset;
      if (!name || !EQ_PRESETS[name]) return;
      activePreset = name;
      eqDb = [...EQ_PRESETS[name].db];
      eqTarget = [...EQ_PRESETS[name].pct];
      document.querySelectorAll('.eq-chip').forEach((c) => c.classList.toggle('active', c === chip));
      applyEqToAudio();
      saveState();
      renderEqBars(performance.now() / 1000);
    });
  });

  // Individually draggable 10-band EQ sliders wired to live Web Audio BiquadFilters
  document.querySelectorAll('.eq-bar-track').forEach((track, bandIdx) => {
    let dragging = false;
    const updateBand = (clientY) => {
      const r = track.getBoundingClientRect();
      if (r.height <= 0) return;
      const pct = Math.max(8, Math.min(96, ((r.bottom - clientY) / r.height) * 100));
      eqTarget[bandIdx] = pct;
      eqDb[bandIdx] = ((pct - 50) / 50) * 12;
      activePreset = '';
      document.querySelectorAll('.eq-chip').forEach((c) => c.classList.remove('active'));
      applyEqToAudio();
      renderEqBars(performance.now() / 1000);
    };
    track.addEventListener('pointerdown', (e) => {
      dragging = true;
      track.setPointerCapture(e.pointerId);
      updateBand(e.clientY);
    });
    track.addEventListener('pointermove', (e) => { if (dragging) updateBand(e.clientY); });
    track.addEventListener('pointerup', () => {
      if (dragging) saveState();
      dragging = false;
    });
    track.addEventListener('pointercancel', () => { dragging = false; });
  });

  const themeBtn = document.getElementById('theme-toggle');
  if (themeBtn) themeBtn.textContent = theme === 'dark' ? 'Light' : 'Dark';
  themeBtn?.addEventListener('click', () => {
    theme = theme === 'dark' ? 'light' : 'dark';
    root.dataset.theme = theme;
    themeBtn.textContent = theme === 'dark' ? 'Light' : 'Dark';
    applyThemeForTrack();
    saveState();
    updatePlaybackFrame(performance.now() / 1000);
  });

  document.querySelectorAll('.term-tab').forEach((tab) => {
    tab.addEventListener('click', () => {
      document.querySelectorAll('.term-tab').forEach((t) => {
        t.classList.toggle('active', t === tab);
        t.setAttribute('aria-pressed', String(t === tab));
      });
      document.querySelectorAll('.term-panel').forEach((p) => p.classList.toggle('active', p.dataset.panel === tab.dataset.tab));
      document.getElementById('copy-term').hidden = !document.querySelector('.term-panel.active [data-copy]');
    });
  });
  document.getElementById('copy-term')?.addEventListener('click', async (e) => {
    const btn = e.currentTarget;
    const command = document.querySelector('.term-panel.active [data-copy]');
    try {
      await navigator.clipboard.writeText(command.textContent);
      btn.textContent = 'Copied';
      setTimeout(() => { btn.textContent = 'Copy command'; }, 1800);
    } catch {
      btn.textContent = 'Select & Copy';
    }
  });

  // --- Sections appear while scrolling ---
  const io = new IntersectionObserver(
    (entries) => {
      entries.forEach((en) => {
        if (en.isIntersecting) {
          en.target.classList.add('in');
          io.unobserve(en.target);
        }
      });
    },
    { threshold: 0.02, rootMargin: '0px 0px 80px 0px' },
  );
  document.querySelectorAll('.reveal').forEach((el) => io.observe(el));

  // --- Animated .btn-astra buttons ---
  const astraFields = Array.from(document.querySelectorAll('.btn-astra')).map((btn) => {
    const canvas = btn.querySelector('.astra-canvas');
    const motes = Array.from({ length: 12 }, (_, idx) => ({
      x: Math.random(),
      // Bias motes gently along upper/lower edges so center text stays crystal-clear
      y: idx % 2 === 0 ? 0.12 + Math.random() * 0.22 : 0.68 + Math.random() * 0.22,
      r: 0.75 + Math.random() * 1.15,
      vx: 0.04 + Math.random() * 0.06,
      phase: Math.random() * Math.PI * 2,
    }));
    const field = { btn, canvas, motes, hovered: false, hoverMix: 0, pointerX: 0.5 };
    btn.addEventListener('pointerenter', () => { field.hovered = true; });
    btn.addEventListener('pointerleave', () => { field.hovered = false; });
    btn.addEventListener('pointermove', (e) => {
      const r = btn.getBoundingClientRect();
      if (r.width > 0) field.pointerX = (e.clientX - r.left) / r.width;
    });
    return field;
  });

  function renderAstraButtons(dt, phase) {
    const dpr = Math.min(2, window.devicePixelRatio || 1);
    const beatHz = (TRACKS[activeIdx].bpm * speed) / 60;
    const beatPulse = playing ? 0.5 + 0.5 * Math.sin(phase * beatHz * Math.PI * 2) : 0.25;

    for (const f of astraFields) {
      const c = f.canvas;
      if (!c) continue;
      const rect = c.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) continue;
      const w = Math.round(rect.width * dpr);
      const h = Math.round(rect.height * dpr);
      if (c.width !== w || c.height !== h) {
        c.width = w;
        c.height = h;
      }
      const ctx = c.getContext('2d');
      ctx.clearRect(0, 0, w, h);

      f.hoverMix += ((f.hovered ? 1 : 0) - f.hoverMix) * Math.min(1, dt * 8);

      // Light spot under the pointer
      if (f.hoverMix > 0.02) {
        const gx = f.pointerX * w;
        const spot = ctx.createRadialGradient(gx, h * 0.5, 0, gx, h * 0.5, w * 0.55);
        spot.addColorStop(0, `rgba(255, 255, 255, ${0.24 * f.hoverMix})`);
        spot.addColorStop(1, 'rgba(255, 255, 255, 0)');
        ctx.fillStyle = spot;
        ctx.fillRect(0, 0, w, h);
      }

      // Two silky flowing acoustic sine ribbons synced to track tempo
      const ampScale = (0.14 + 0.08 * beatPulse + 0.1 * f.hoverMix) * h;
      for (let layer = 0; layer < 2; layer++) {
        ctx.beginPath();
        const freq = (layer === 0 ? 2.4 : 3.9) * Math.PI * 2 / w;
        const spd = (layer === 0 ? 1.8 : -2.5) * (1 + f.hoverMix * 0.8) * speed;
        for (let x = 0; x <= w; x += 2 * dpr) {
          const env = Math.sin((x / w) * Math.PI);
          const y = h * (layer === 0 ? 0.54 : 0.46)
            + Math.sin(x * freq + phase * spd + layer * 1.4) * ampScale * env;
          if (x === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
        }
        ctx.strokeStyle = layer === 0
          ? `rgba(255, 255, 255, ${0.34 + 0.18 * f.hoverMix})`
          : `rgba(255, 255, 255, ${0.18 + 0.14 * f.hoverMix})`;
        ctx.lineWidth = (layer === 0 ? 1.6 : 1.1) * dpr;
        ctx.stroke();
      }

      // Dots along the upper and lower edge
      const driftMult = 1 + f.hoverMix * 1.4;
      for (const m of f.motes) {
        m.x += m.vx * dt * driftMult;
        if (m.x > 1.05) m.x = -0.05;
        const mx = m.x * w;
        const my = (m.y + Math.sin(phase * 1.6 + m.phase) * 0.05) * h;
        const alpha = (0.28 + 0.45 * (0.5 + 0.5 * Math.sin(phase * 2.4 + m.phase))) * (0.85 + 0.35 * f.hoverMix);
        ctx.fillStyle = `rgba(255, 255, 255, ${Math.min(1, alpha)})`;
        ctx.beginPath();
        ctx.arc(mx, my, m.r * dpr, 0, Math.PI * 2);
        ctx.fill();
      }
    }
  }

  let lastTs = 0;
  let lastSaveTs = 0;
  let frame = 0;
  let slowTimer = null;

  function advance(dt, phase, now) {
    progress += (dt * speed) / TRACKS[activeIdx].duration;
    if (progress >= 1) {
      switchTrack(activeIdx + 1);
      return;
    }
    updatePlaybackFrame(phase);
    if (now - lastSaveTs > 1500) {
      lastSaveTs = now;
      saveState();
    }
  }

  function tick(now) {
    const dt = Math.min(0.05, (now - lastTs) / 1000);
    lastTs = now;
    const phase = now / 1000;
    if (playing) advance(dt, phase, now);
    renderAstraButtons(dt, phase);
    frame = requestAnimationFrame(tick);
  }

  // Reduced motion: no animation loop, only the playback position, once a second, after Play is pressed.
  function syncMotion() {
    if (!motionQuery.matches) {
      clearInterval(slowTimer);
      slowTimer = null;
      if (!frame) {
        lastTs = performance.now();
        frame = requestAnimationFrame(tick);
      }
      return;
    }
    cancelAnimationFrame(frame);
    frame = 0;
    renderAstraButtons(0, 0);
    if (playing && !slowTimer) {
      slowTimer = setInterval(() => advance(1, 0, performance.now()), 1000);
    } else if (!playing) {
      clearInterval(slowTimer);
      slowTimer = null;
    }
  }

  motionQuery.addEventListener('change', () => {
    if (motionQuery.matches) playing = false;
    syncUi();
    syncAudioPlayback();
  });

  window.addEventListener('keydown', (e) => {
    if (e.repeat || e.metaKey || e.ctrlKey || e.altKey) return;
    const tag = e.target?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || tag === 'BUTTON' || tag === 'A') return;
    if (e.code === 'Space') {
      e.preventDefault();
      playing = !playing;
      saveState();
      syncUi();
      syncAudioPlayback();
    } else if (e.code === 'ArrowRight' || e.code === 'ArrowLeft') {
      e.preventDefault();
      const delta = (e.code === 'ArrowRight' ? 5 : -5) / TRACKS[activeIdx].duration;
      progress = Math.max(0, Math.min(0.995, progress + delta));
      seqStep = Math.floor((progress * TRACKS[activeIdx].duration * TRACKS[activeIdx].bpm) / 15) % 16;
      saveState();
      updatePlaybackFrame(performance.now() / 1000);
    }
  });

  window.addEventListener('resize', () => {
    updatePlaybackFrame(performance.now() / 1000);
    if (motionQuery.matches) renderAstraButtons(0, 0);
  });
  syncUi();
})();

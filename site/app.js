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

  const SOUNDS = [
    {
      lufs: '-13.8 LUFS · -0.2 dB',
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
    },
    {
      lufs: '-9.4 LUFS · -4.6 dB',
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
    },
    {
      lufs: '-16.2 LUFS · +2.2 dB',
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
    },
    {
      lufs: '-14.0 LUFS · 0.0 dB',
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
    },
  ];

  // The songs in the pictures of the app, each with the heights of its waveform
  const SONGS = [{"art":0,"title":"Harbour Lights","artist":"Vela Nord","album":"Harbour Lights","duration":244,"accentDark":"#2dc1b3","rgbDark":"45, 193, 179","accentLight":"#1e8278","rgbLight":"30, 130, 120","web":[0.167,0.111,0.093,0.222,0.093,0.167,0.463,0.278,0.519,0.333,0.389,0.593,0.241,0.593,0.5,0.407,0.611,0.611,0.963,0.926,0.593,0.889,0.759,0.87,1.0,0.556,1.0,0.796,0.5,0.519,0.278,0.481,0.593,0.426,0.537,0.444,0.389,0.463,0.389,0.759,0.685,0.574,0.778,0.944,0.889,0.722,0.759,0.852,0.944,0.87,0.352,0.167,0.13,0.278,0.13,0.296,0.333,0.167,0.611,0.611,0.889,0.963,0.519,1.0,0.778,0.667,0.889,0.593,0.833,0.852,0.093,0.241,0.167,0.093,0.074],"phone":[0.163,0.106,0.078,0.234,0.191,0.092,0.163,0.475,0.277,0.277,0.518,0.333,0.291,0.589,0.418,0.248,0.418,0.589,0.291,0.404,0.617,0.617,0.702,0.972,0.929,0.603,0.745,0.887,0.518,0.872,1.0,0.56,0.603,1.0,0.787,0.39,0.518,0.461,0.348,0.475,0.589,0.418,0.475,0.546,0.447,0.376,0.461,0.39,0.645,0.759,0.688,0.574,0.773,0.957,0.603,0.887,0.73,0.759,0.844,0.957,0.83,0.887,0.362,0.163,0.078,0.277,0.234,0.135,0.305,0.333,0.149,0.163,0.617,0.617,0.546,0.957,0.66,0.518,0.589,1.0,0.56,0.66,0.901,0.603,0.589,0.844,0.858,0.092,0.206,0.248,0.078,0.092,0.078]},
    {"art":1,"title":"Paper Weather","artist":"Kite Season","album":"Paper Weather","duration":192,"accentDark":"#ff8063","rgbDark":"255, 128, 99","accentLight":"#b15945","rgbLight":"177, 89, 69","web":[0.13,0.204,0.093,0.093,0.204,0.222,0.333,0.222,0.352,0.426,0.315,0.259,0.352,0.537,0.426,0.185,0.444,0.667,0.759,0.519,0.556,0.852,0.944,0.667,0.444,0.833,1.0,0.648,0.37,0.481,0.5,0.389,0.241,0.389,0.444,0.389,0.296,0.389,0.519,0.722,0.426,0.648,0.833,0.889,0.593,0.648,0.796,0.87,0.63,0.556,0.148,0.259,0.167,0.167,0.259,0.352,0.167,0.093,0.685,0.889,0.722,0.611,0.759,1.0,0.852,0.537,0.759,1.0,1.0,0.648,0.074,0.259,0.204,0.185,0.074],"phone":[0.135,0.206,0.163,0.078,0.078,0.163,0.22,0.333,0.22,0.22,0.362,0.404,0.418,0.319,0.234,0.362,0.546,0.489,0.305,0.177,0.447,0.674,0.773,0.546,0.518,0.56,0.773,0.957,0.674,0.362,0.447,0.844,1.0,0.745,0.645,0.319,0.447,0.504,0.376,0.277,0.234,0.404,0.447,0.447,0.404,0.291,0.39,0.475,0.73,0.617,0.433,0.645,0.844,0.887,0.674,0.589,0.645,0.801,0.865,0.645,0.603,0.56,0.149,0.262,0.191,0.163,0.163,0.234,0.362,0.177,0.149,0.106,0.681,0.816,0.901,0.73,0.617,0.773,0.901,1.0,0.702,0.532,0.759,1.0,1.0,0.915,0.645,0.078,0.262,0.22,0.177,0.078,0.078]},
    {"art":2,"title":"Night Bus 14","artist":"Maro Tanner","album":"Night Bus 14","duration":214,"accentDark":"#ab9bff","rgbDark":"171, 155, 255","accentLight":"#776cb1","rgbLight":"119, 108, 177","web":[0.13,0.167,0.093,0.204,0.148,0.093,0.537,0.333,0.5,0.593,0.352,0.481,0.593,0.444,0.667,0.519,0.407,0.611,0.852,0.611,0.87,0.852,0.5,1.0,0.759,0.463,0.852,0.685,0.352,0.463,0.241,0.481,0.407,0.352,0.481,0.463,0.296,0.481,0.593,0.63,0.685,0.944,0.63,1.0,0.741,0.741,0.963,0.685,0.778,1.0,0.204,0.241,0.315,0.296,0.315,0.333,0.241,0.241,0.537,0.556,0.87,0.944,0.463,1.0,0.852,0.556,1.0,0.833,0.648,0.963,0.111,0.13,0.296,0.148,0.074],"phone":[0.121,0.163,0.078,0.191,0.206,0.149,0.092,0.404,0.546,0.333,0.504,0.603,0.404,0.348,0.475,0.589,0.447,0.475,0.674,0.518,0.404,0.617,0.858,0.645,0.617,0.872,0.844,0.589,0.56,1.0,0.773,0.475,0.716,0.844,0.688,0.277,0.475,0.447,0.291,0.475,0.404,0.362,0.262,0.489,0.461,0.234,0.489,0.603,0.447,0.631,0.688,0.943,0.631,0.73,1.0,0.752,0.745,0.745,0.972,0.603,0.787,1.0,0.206,0.135,0.234,0.319,0.163,0.177,0.333,0.234,0.163,0.248,0.546,0.56,0.56,0.957,0.73,0.461,0.546,1.0,0.603,0.546,1.0,0.844,0.504,0.66,0.972,0.106,0.078,0.291,0.149,0.078,0.078]},
    {"art":3,"title":"Moss","artist":"Hollow Pines","album":"Slow Growth","duration":205,"accentDark":"#82b748","rgbDark":"130, 183, 72","accentLight":"#5a7f32","rgbLight":"90, 127, 50","web":[0.185,0.167,0.093,0.241,0.167,0.148,0.481,0.426,0.37,0.407,0.315,0.296,0.611,0.463,0.481,0.593,0.444,0.574,0.833,0.63,0.63,0.778,0.685,0.519,0.926,0.667,0.704,1.0,0.63,0.389,0.519,0.352,0.278,0.537,0.333,0.259,0.556,0.389,0.463,0.87,0.556,0.704,0.963,0.778,1.0,0.815,0.722,0.704,1.0,0.815,0.259,0.296,0.13,0.167,0.315,0.074,0.259,0.259,0.296,0.759,0.741,0.593,0.63,0.759,0.574,0.63,0.685,0.37,0.741,0.796,0.093,0.241,0.148,0.093,0.074],"phone":[0.191,0.163,0.078,0.177,0.248,0.163,0.135,0.305,0.475,0.418,0.376,0.404,0.404,0.319,0.291,0.603,0.461,0.348,0.489,0.589,0.447,0.589,0.546,0.83,0.631,0.645,0.759,0.773,0.518,0.504,0.929,0.674,0.603,0.702,1.0,0.248,0.333,0.518,0.348,0.305,0.277,0.546,0.333,0.262,0.546,0.433,0.39,0.305,0.83,0.872,0.567,0.702,0.972,0.773,0.631,1.0,0.816,0.73,0.702,1.0,1.0,0.816,0.262,0.305,0.149,0.121,0.163,0.319,0.149,0.163,0.262,0.262,0.305,0.475,0.759,0.752,0.504,0.631,0.773,0.603,0.574,0.631,0.702,0.376,0.56,0.745,0.801,0.078,0.106,0.234,0.092,0.078,0.078]},
    {"art":7,"title":"The Back Door","artist":"Odd Lanterns","album":"The Back Door","duration":238,"accentDark":"#ff837a","rgbDark":"255, 131, 122","accentLight":"#b15b55","rgbLight":"177, 91, 85","web":[0.185,0.167,0.093,0.222,0.167,0.13,0.463,0.315,0.444,0.593,0.333,0.407,0.444,0.389,0.593,0.574,0.481,0.704,1.0,0.704,0.889,0.907,0.593,1.0,0.87,0.667,1.0,0.648,0.315,0.407,0.204,0.407,0.426,0.296,0.463,0.426,0.259,0.352,0.444,0.407,0.704,0.741,0.352,0.852,0.685,0.463,0.889,0.611,0.537,0.741,0.185,0.241,0.315,0.241,0.352,0.315,0.167,0.185,0.537,0.537,0.778,0.907,0.556,0.722,0.926,0.537,0.981,0.833,0.667,0.87,0.074,0.111,0.167,0.13,0.074],"phone":[0.177,0.163,0.092,0.22,0.206,0.163,0.121,0.418,0.461,0.319,0.433,0.589,0.404,0.333,0.404,0.447,0.39,0.461,0.589,0.574,0.489,0.702,1.0,0.759,0.702,0.887,0.915,0.589,0.617,1.0,0.858,0.674,1.0,0.887,0.66,0.22,0.404,0.376,0.191,0.404,0.433,0.305,0.191,0.461,0.418,0.206,0.348,0.447,0.305,0.404,0.702,0.73,0.362,0.589,0.858,0.688,0.475,0.617,0.887,0.404,0.546,0.745,0.191,0.149,0.234,0.319,0.135,0.177,0.348,0.163,0.149,0.191,0.532,0.518,0.546,0.901,0.631,0.56,0.418,0.929,0.631,0.546,0.986,0.844,0.461,0.66,0.872,0.078,0.078,0.163,0.121,0.078,0.078]},
    {"art":4,"title":"Kitchen Radio","artist":"Ines Moravec","album":"Kitchen Radio","duration":252,"accentDark":"#e5962f","rgbDark":"229, 150, 47","accentLight":"#9f6821","rgbLight":"159, 104, 33","web":[0.093,0.111,0.093,0.148,0.185,0.093,0.333,0.519,0.37,0.37,0.519,0.574,0.259,0.426,0.611,0.333,0.537,0.833,0.778,0.574,0.741,0.889,0.519,0.741,1.0,0.556,0.574,0.87,0.611,0.259,0.389,0.537,0.352,0.352,0.648,0.463,0.352,0.611,0.611,0.5,0.63,1.0,0.556,0.722,0.981,0.722,0.593,0.685,1.0,0.611,0.278,0.296,0.167,0.167,0.37,0.222,0.167,0.241,0.556,0.481,0.481,0.833,0.611,0.667,0.889,0.852,0.519,0.426,0.944,0.722,0.074,0.185,0.13,0.111,0.074],"phone":[0.078,0.121,0.078,0.092,0.149,0.177,0.106,0.277,0.333,0.518,0.376,0.262,0.362,0.589,0.404,0.262,0.333,0.603,0.475,0.333,0.532,0.83,0.773,0.447,0.589,0.745,0.901,0.631,0.617,0.745,1.0,0.56,0.574,0.518,0.887,0.376,0.234,0.39,0.546,0.447,0.348,0.362,0.66,0.56,0.475,0.362,0.617,0.603,0.461,0.504,0.631,1.0,0.56,0.518,0.716,0.986,0.716,0.56,0.688,1.0,0.752,0.617,0.277,0.291,0.277,0.177,0.163,0.277,0.376,0.177,0.149,0.248,0.567,0.489,0.489,0.631,0.83,0.617,0.546,0.901,0.901,0.844,0.518,0.433,0.943,0.943,0.73,0.078,0.177,0.191,0.106,0.092,0.078]},
    {"art":5,"title":"Loom","artist":"Slow Machines","album":"Loom","duration":234,"accentDark":"#ff77b6","rgbDark":"255, 119, 182","accentLight":"#b1537e","rgbLight":"177, 83, 126","web":[0.111,0.148,0.093,0.204,0.13,0.111,0.463,0.481,0.333,0.444,0.463,0.315,0.426,0.593,0.333,0.481,0.611,0.537,0.593,0.889,0.593,0.852,0.87,0.741,1.0,0.944,0.704,0.722,0.574,0.352,0.296,0.463,0.37,0.315,0.537,0.352,0.315,0.611,0.444,0.667,0.741,0.667,0.463,0.685,0.759,0.556,1.0,0.704,0.574,0.981,0.241,0.204,0.241,0.278,0.185,0.167,0.352,0.148,0.796,0.889,0.5,0.611,0.852,0.704,0.87,0.907,0.741,0.611,1.0,0.778,0.111,0.204,0.093,0.074,0.074],"phone":[0.106,0.149,0.078,0.121,0.191,0.135,0.106,0.291,0.461,0.489,0.333,0.447,0.447,0.475,0.291,0.433,0.603,0.461,0.291,0.489,0.617,0.546,0.589,0.532,0.901,0.589,0.631,0.872,0.745,0.631,1.0,0.957,0.702,0.518,0.73,0.404,0.362,0.291,0.362,0.475,0.362,0.305,0.546,0.461,0.362,0.319,0.603,0.447,0.447,0.66,0.73,0.674,0.475,0.56,0.688,0.759,0.56,0.801,1.0,0.574,0.56,0.986,0.248,0.163,0.191,0.277,0.262,0.177,0.177,0.348,0.277,0.149,0.787,0.901,0.73,0.617,0.589,0.858,0.702,0.73,0.887,0.915,0.745,0.617,1.0,0.957,0.787,0.106,0.191,0.191,0.078,0.078,0.078]},
    {"art":6,"title":"Rail Song","artist":"Tram Nine","album":"Overhead Lines","duration":224,"accentDark":"#5bb1ff","rgbDark":"91, 177, 255","accentLight":"#3d77ac","rgbLight":"61, 119, 172","web":[0.111,0.148,0.093,0.204,0.093,0.167,0.5,0.296,0.611,0.444,0.296,0.574,0.315,0.537,0.574,0.315,0.685,0.685,0.722,0.963,0.519,1.0,0.852,0.741,1.0,0.611,0.778,1.0,0.593,0.5,0.37,0.315,0.481,0.426,0.444,0.444,0.296,0.352,0.389,0.667,0.87,0.593,0.5,0.87,0.648,0.796,0.833,0.519,0.815,0.685,0.222,0.241,0.148,0.278,0.278,0.167,0.389,0.241,0.5,0.815,0.481,0.963,0.741,0.63,0.907,0.537,0.907,0.889,0.593,0.667,0.093,0.13,0.204,0.222,0.074],"phone":[0.106,0.135,0.078,0.163,0.191,0.092,0.177,0.504,0.319,0.291,0.617,0.433,0.333,0.574,0.433,0.319,0.348,0.56,0.404,0.319,0.688,0.702,0.504,0.73,0.957,0.518,0.532,1.0,0.574,0.745,1.0,0.617,0.574,0.773,1.0,0.163,0.348,0.504,0.262,0.319,0.475,0.433,0.333,0.447,0.447,0.291,0.348,0.39,0.418,0.66,0.872,0.603,0.504,0.844,0.858,0.66,0.801,0.844,0.56,0.631,0.816,0.681,0.22,0.234,0.234,0.177,0.291,0.277,0.191,0.262,0.404,0.248,0.504,0.83,0.702,0.716,0.957,0.745,0.532,0.901,0.83,0.546,0.915,0.887,0.603,0.447,0.674,0.106,0.078,0.191,0.22,0.078,0.078]}];
  const TRACKS = SONGS.map((song, i) => ({ ...SOUNDS[i % SOUNDS.length], bpm: SOUNDS[i % SOUNDS.length].bpm + (i > 3 ? 6 : 0), ...song, artSvg: `<img src="app/cover-${song.art}.svg" width="40" height="40" alt="">` }));
  const STORAGE_KEY = 'onritsu.site.v2';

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

  function showPictures() {
    document.querySelectorAll('.stage img').forEach((img) => {
      const on = Number(img.dataset.art) === TRACKS[activeIdx].art;
      if (on && !img.getAttribute('src')) img.src = img.dataset.src;
      img.classList.toggle('on', on);
    });
  }
  window.addEventListener('load', () => document.querySelectorAll('.stage img').forEach((img) => { if (!img.getAttribute('src')) img.src = img.dataset.src; }));
  document.querySelectorAll('.app-row').forEach((row) => row.addEventListener('click', () => switchTrack(Number(row.dataset.song))));
  document.querySelectorAll('[data-go]').forEach((btn) => btn.addEventListener('click', () => document.getElementById(`phone-${btn.dataset.go}`).click()));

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

    const inactive = 'rgba(255,255,255,0.2)';
    const hoverCol = 'rgba(255,255,255,0.44)';
    const accent = TRACKS[activeIdx].accentDark;
    const count = peaks.length;
    const pitch = w / (count - 0.38);
    const barW = pitch * 0.62, gap = pitch - barW;
    for (let i = 0; i < count; i++) {
      const ratio = (i + 0.5) / count;
      const bh = peaks[i] * (h - 4 * dpr);
      const x = i * (barW + gap);
      const y = (h - bh) / 2;
      if (ratio <= prog) ctx.fillStyle = accent;
      else if (hover !== null && ratio <= hover) ctx.fillStyle = hoverCol;
      else ctx.fillStyle = inactive;
      ctx.beginPath();
      ctx.rect(x, y, barW, bh);
      ctx.fill();
    }
  }

  function updatePlaybackFrame(phase) {
    const tr = TRACKS[activeIdx];
    const curEl = document.getElementById('wave-cur');
    if (curEl) curEl.textContent = formatTime((hoverRatio ?? progress) * tr.duration);

    const phoneCur = document.getElementById('phone-cur');
    if (phoneCur && curEl) phoneCur.textContent = curEl.textContent;
    drawWaveform(desktopWave, tr.web, progress, hoverRatio);
    drawWaveform(phoneWave, tr.phone, progress, hoverRatio);
    renderEqBars(phase);
  }

  function syncUi() {
    const tr = TRACKS[activeIdx];
    applyThemeForTrack();
    showPictures();
    coverPicks.forEach((btn, i) => btn.setAttribute('aria-pressed', String(i === activeIdx)));

    [document.getElementById('desktop-play'), document.getElementById('phone-play')].forEach((b) => {
      if (b) b.innerHTML = playing ? SVG_PAUSE : SVG_PLAY;
    });

    const gainEl = document.getElementById('eq-gain-readout');
    if (gainEl) gainEl.textContent = tr.lufs;

    const durEl = document.getElementById('wave-dur');
    if (durEl) durEl.textContent = formatTime(tr.duration);
    const phoneDur = document.getElementById('phone-dur');
    if (phoneDur) phoneDur.textContent = formatTime(tr.duration);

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

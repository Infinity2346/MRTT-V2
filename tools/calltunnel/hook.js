// Обвязка: подсовывает странице WB наш «модем» вместо камеры и забирает
// входящее видео. Ставится в саму страницу chat.wb.ru — и на телефоне (WebView),
// и на сервере (headless-браузер). Так весь протокол, шифрование и пропуска
// остаются у WB: страница думает, что показывает камеру и получает видео
// собеседника, а на самом деле через эту дорожку едут байты туннеля.
//
// Подключение (модуль, рядом должен лежать modem.js):
//   import { install } from './hook.js';
//   install({ ws: 'ws://127.0.0.1:8899/tunnel', replaceCamera: true });
//
// Что именно подменяется:
//   1) navigator.mediaDevices.getUserMedia — вместо камеры отдаём canvas с
//      картинкой модема (изображение всё равно уходит в звонок через WB);
//   2) HTMLMediaElement.srcObject — ловим поток собеседника, который страница
//      сама вешает на <video>, и читаем из него кадры;
//   3) WebSocket до нашего сервера/приложения — туда уходят принятые байты и
//      оттуда приходят байты на отправку.
//
// Важно: страница может брать камеру не сразу и не один раз, а ещё и в воркере.
// В воркере нет navigator.mediaDevices, поэтому поток всегда создаётся здесь,
// в окне, — и мы его видим.

import { MediaLink } from './modem.js';

const state = {
  link: null,
  ws: null,
  canvas: null,
  outStream: null,
  remote: new Set(),
  installed: false,
  started: 0,
  sent: 0,
  got: 0,
  errors: 0,
};

function log(...args) {
  try { console.log('[туннель]', ...args); } catch { /* пусто */ }
}

/** Поток-обманка: canvas с модемом (+ микрофон, если он есть). */
function fakeCamera(real) {
  const stream = state.canvas.captureStream(30);
  for (const t of stream.getTracks()) {
    try { t.contentHint = 'detail'; } catch { /* старый браузер */ }
  }
  if (real) {
    for (const t of real.getAudioTracks()) stream.addTrack(t);
  }
  return stream;
}

function pickVideo(stream) {
  // Берём самую большую входящую дорожку: экран/камера собеседника.
  const track = stream.getVideoTracks()[0];
  if (!track) return null;
  return track;
}

function attachRemote(stream) {
  if (!stream || state.remote.has(stream) || !state.link) return;
  if (stream === state.outStream) return; // это наш модем, он не входящий
  state.remote.add(stream);
  const uniq = [...state.remote];
  // Модему нужен <video>: страница уже сама его создала, но проще держать свой
  // скрытый, чтобы не зависеть от её разметки.
  let video = uniq.length === 1 ? document.getElementById('mrtt-modem-in') : null;
  if (!video) {
    video = document.createElement('video');
    video.id = 'mrtt-modem-in';
    video.autoplay = true;
    video.muted = true;
    video.playsInline = true;
    video.style.cssText = 'position:fixed;left:-9999px;width:1280px;height:720px';
    document.body.appendChild(video);
  }
  video.srcObject = stream;
  video.play().catch(() => {});
  log('входящее видео найдено, включаю приём');
  state.link.video = video;
  if (!state.link.running) state.link.start();
}

/** Замена getUserMedia: страница просит камеру — получает модем. */
function wrapCapture() {
  const devices = navigator.mediaDevices;
  if (!devices || devices.getUserMedia.__mrttWrapped) return;
  const original = devices.getUserMedia.bind(devices);
  const wrapped = async (constraints) => {
    const real = await original(constraints).catch((err) => {
      // Камеры может не быть вовсе (сервер) — тогда только модем.
      if (!constraints || (!constraints.video && !constraints.audio)) throw err;
      return null;
    });
    const wantsVideo = !constraints || !!constraints.video;
    if (!wantsVideo) return real;
    state.outStream = fakeCamera(real);
    log('вместо камеры отдаю картинку туннеля');
    return state.outStream;
  };
  wrapped.__mrttWrapped = true;
  devices.getUserMedia = wrapped;
}

/** Ловим всё, что страница вешает на <video>/<audio> как поток. */
function wrapSrcObject() {
  const proto = HTMLMediaElement.prototype;
  const desc = Object.getOwnPropertyDescriptor(proto, 'srcObject');
  if (!desc || desc.set.__mrttWrapped) return;
  const set = function (value) {
    desc.set.call(this, value);
    try {
      if (value && typeof value.getVideoTracks === 'function') attachRemote(value);
    } catch { /* чужой объект */ }
  };
  set.__mrttWrapped = true;
  Object.defineProperty(proto, 'srcObject', { get: desc.get, set, configurable: true });
}

function openPipe(url) {
  const ws = new WebSocket(url);
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => log('канал до сервера открыт');
  ws.onmessage = (ev) => {
    if (!state.link || typeof ev.data === 'string') return;
    state.link.send(new Uint8Array(ev.data));
  };
  ws.onclose = () => {
    log('канал до сервера закрыт, пробую снова');
    setTimeout(() => openPipe(url), 2000);
  };
  ws.onerror = () => { state.errors++; };
  state.ws = ws;
  return ws;
}

export function install(options = {}) {
  if (state.installed) return stats();
  const { ws, replaceCamera = true, fps = 30, bitrate = 4_000_000 } = options;

  const canvas = document.createElement('canvas');
  canvas.id = 'mrtt-modem-out';
  canvas.width = 1280;
  canvas.height = 720;
  canvas.style.cssText = 'position:fixed;left:-9999px;width:1280px;height:720px';
  (document.body || document.documentElement).appendChild(canvas);
  state.canvas = canvas;

  const link = new MediaLink({
    canvas,
    video: null,
    fps,
    bitrate,
    onData: (bytes) => {
      state.got += bytes.length;
      if (state.ws && state.ws.readyState === WebSocket.OPEN) state.ws.send(bytes);
    },
  });
  // video появится, когда страница создаст входящее видео
  state.link = link;

  if (replaceCamera) wrapCapture();
  wrapSrcObject();
  if (ws) openPipe(ws);
  state.installed = true;
  state.started = Date.now();
  log('обвязка стоит');
  return stats();
}

export function stats() {
  const s = state.link ? state.link.stats() : {};
  return {
    стоит: state.installed,
    входящееВидео: state.remote.size > 0,
    отданоБайт: state.got,
    принятоБайт: s.outKBps ? Math.round(s.outKBps * 1024) : 0,
    кбвс: s.outKBps ? +s.outKBps.toFixed(1) : 0,
    битыхКадров: s.badFrames || 0,
    задержкаМс: s.rtt || 0,
    ошибок: state.errors,
  };
}

// Удобно дергать из WebView/консоли сервера.
if (typeof window !== 'undefined') {
  window.__mrttTunnel = { install, stats };
}

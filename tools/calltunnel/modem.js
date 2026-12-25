// Транспорт «данные внутри видеозвонка».
//
// Зачем: у WB звонок — это собственный стек (свой протокол, QUIC/WebSocket,
// Opus, подписанные пропуска). Отдельного «канала для байтов» в нём нет,
// отдавать трафик наружу WB перестал. Единственное, что реально доходит от
// участника к участнику, — это звук и видео. Значит, байты нужно везти ими.
//
// Как: кадр 1280x720 нарезан на клетки 8x8 (160x90 = 14400 клеток). Клетка —
// один бит: белая = 1, чёрная = 0. Отправитель рисует кадр на canvas, из canvas
// берётся видеопоток (canvas.captureStream). Получатель смотрит <video>,
// сжимает картинку обратно до 160x90 (усреднение по клетке) и читает биты.
// Сверху — свой протокол: пакеты по 1 КБ, контрольная сумма, подтверждения,
// повторы потерянного. Это и есть туннель: он кладёт произвольные байты в
// видеодорожку, которую WB исправно доставляет.
//
// ВАЖНО: это нижний слой. Сам туннель (IP-пакеты, шифрование, прокси) — выше,
// ему всё равно, откуда берутся байты.

export const CELL = 8;
export const GW = 160; // клеток по горизонтали
export const GH = 90; // клеток по вертикали
export const W = GW * CELL; // 1280
export const H = GH * CELL; // 720

const MAGIC = 0xb5c3;
const CAL_FROM = 56; // с этой клетки в первой строке идёт «шахматка» для калибровки
const CAL_TO = GW; // до конца строки
const PAYLOAD_BIT0 = GW; // данные начинаются со второй строки
const MID_CELL = CELL / 2;
export const MAX_DATA = 1023; // максимум полезных байт в одном кадре (поле длины — 10 бит)
const SEQ_MOD = 4096;

const KIND_DATA = 0;
const KIND_CTRL = 1;

// ---------------------------------------------------------------- биты/CRC

function putBits(bits, off, value, n) {
  for (let i = 0; i < n; i++) bits[off + i] = (value >>> (n - 1 - i)) & 1;
}

function getBits(bits, off, n) {
  let v = 0;
  for (let i = 0; i < n; i++) v = ((v << 1) | bits[off + i]) >>> 0;
  return v;
}

const CRC16 = (() => {
  const t = new Uint16Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i << 8;
    for (let k = 0; k < 8; k++) c = c & 0x8000 ? ((c << 1) ^ 0x1021) & 0xffff : (c << 1) & 0xffff;
    t[i] = c;
  }
  return t;
})();

function crc16(bytes) {
  let c = 0xffff;
  for (const b of bytes) c = ((c << 8) ^ CRC16[((c >>> 8) ^ b) & 0xff]) & 0xffff;
  return c;
}

const CRC32 = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = c & 1 ? (c >>> 1) ^ 0xedb88320 : c >>> 1;
    t[i] = c >>> 0;
  }
  return t;
})();

export function crc32(bytes) {
  let c = 0xffffffff;
  for (const b of bytes) c = (c >>> 8) ^ CRC32[(c ^ b) & 0xff];
  return (c ^ 0xffffffff) >>> 0;
}

// ---------------------------------------------------------------- кадр

/** Собрать картинку кадра: массив яркостей GW*GH (1 = клетка белая). */
export function packFrame(kind, seq, payload) {
  const len = payload.length;
  const bits = new Uint8Array(GW * GH);
  const hb = new Uint8Array(3);
  hb[0] = ((kind & 3) << 6) | ((len >> 4) & 0x3f);
  hb[1] = ((len & 0xf) << 4) | ((seq >> 8) & 0xf);
  hb[2] = seq & 0xff;
  putBits(bits, 0, MAGIC, 16);
  putBits(bits, 16, kind, 2);
  putBits(bits, 18, len, 10);
  putBits(bits, 28, seq, 12);
  putBits(bits, 40, crc16(hb), 16);
  // шахматка: по ней получатель подбирает порог «белое/чёрное» в каждом кадре
  for (let i = CAL_FROM; i < CAL_TO; i++) bits[i] = (i - CAL_FROM) % 2 === 0 ? 1 : 0;
  // данные
  for (let i = 0; i < len; i++) {
    const b = payload[i];
    const off = PAYLOAD_BIT0 + i * 8;
    for (let k = 0; k < 8; k++) bits[off + k] = (b >>> (7 - k)) & 1;
  }
  return bits;
}

/** Прочитать кадр из массива яркостей (0..255). null — кадр битый. */
export function unpackFrame(lum) {
  let s1 = 0, n1 = 0, s0 = 0, n0 = 0;
  for (let i = CAL_FROM; i < CAL_TO; i++) {
    if ((i - CAL_FROM) % 2 === 0) { s1 += lum[i]; n1++; } else { s0 += lum[i]; n0++; }
  }
  if (!n1 || !n0) return null;
  const m1 = s1 / n1, m0 = s0 / n0;
  if (m1 - m0 < 25) return null; // картинки не видно — нет контраста
  const thr = (m1 + m0) / 2;
  const bits = new Uint8Array(GW * GH);
  for (let i = 0; i < bits.length; i++) bits[i] = lum[i] > thr ? 1 : 0;
  if (getBits(bits, 0, 16) !== MAGIC) return null;
  const kind = getBits(bits, 16, 2);
  const len = getBits(bits, 18, 10);
  const seq = getBits(bits, 28, 12);
  const hb = new Uint8Array(3);
  hb[0] = (kind << 6) | ((len >> 4) & 0x3f);
  hb[1] = ((len & 0xf) << 4) | ((seq >> 8) & 0xf);
  hb[2] = seq & 0xff;
  if (getBits(bits, 40, 16) !== crc16(hb)) return null;
  if (len > MAX_DATA) return null;
  const payload = new Uint8Array(len);
  for (let i = 0; i < len; i++) {
    let b = 0;
    const off = PAYLOAD_BIT0 + i * 8;
    for (let k = 0; k < 8; k++) b = (b << 1) | bits[off + k];
    payload[i] = b;
  }
  return { kind, seq, payload };
}

// ---------------------------------------------------------------- отрисовка

function drawBits(ctx, bits, cell) {
  const img = ctx.createImageData(GW, GH);
  const d = img.data;
  for (let i = 0; i < bits.length; i++) {
    const v = bits[i] ? 255 : 0;
    const o = i * 4;
    d[o] = d[o + 1] = d[o + 2] = v;
    d[o + 3] = 255;
  }
  ctx.putImageData(img, 0, 0);
  void cell;
}


/**
 * Яркость каждой клетки: берём только середину клетки (четверть по краям
 * отбрасываем), потому что кодеки размазывают края.
 * @param {Uint8ClampedArray} rgba пиксели уменьшенной картинки
 * @param {number} cellPx сколько пикселей приходится на клетку в этой картинке
 */
export function readLum(rgba, cellPx) {
  const midW = GW * cellPx;
  const lum = new Uint8Array(GW * GH);
  const from = Math.max(0, Math.floor(cellPx / 4));
  const to = Math.max(from + 1, Math.ceil((cellPx * 3) / 4));
  for (let cy = 0; cy < GH; cy++) {
    for (let cx = 0; cx < GW; cx++) {
      let s = 0;
      let n = 0;
      for (let y = cy * cellPx + from; y < cy * cellPx + to; y++) {
        for (let x = cx * cellPx + from; x < cx * cellPx + to; x++) {
          const o = (y * midW + x) * 4;
          s += (rgba[o] * 77 + rgba[o + 1] * 151 + rgba[o + 2] * 28) >> 8;
          n++;
        }
      }
      lum[cy * GW + cx] = n ? s / n : 0;
    }
  }
  return lum;
}

// ---------------------------------------------------------------- звено

const WINDOW = 48; // сколько пакетов может быть «в полёте»
const RTO_MS = 320; // через сколько повторяем неподтверждённый пакет
const CTRL_MS = 70; // как часто шлём подтверждения

export class MediaLink {
  /**
   * @param {{canvas: HTMLCanvasElement, video: HTMLVideoElement,
   *          fps?: number, bitrate?: number, onData?: (Uint8Array)=>void}} o
   */
  constructor(o) {
    this.canvas = o.canvas;
    this.video = o.video;
    this.fps = o.fps || 30;
    this.bitrate = o.bitrate || 4_000_000;
    this.onData = o.onData || (() => {});
    this.onStats = o.onStats || (() => {});

    this.canvas.width = W;
    this.canvas.height = H;
    this.ctx = this.canvas.getContext('2d');
    this.ctx.imageSmoothingEnabled = false;

    this.small = document.createElement('canvas');
    this.small.width = GW;
    this.small.height = GH;
    this.sctx = this.small.getContext('2d', { willReadFrequently: true });

    // картинка с видеодорожки уменьшается вдвое: 1280x720 -> 640x360,
    // дальше на каждую клетку приходится 4x4 пикселя, из них берём середину
    this.midW = GW * MID_CELL;
    this.midH = GH * MID_CELL;
    this.mid = document.createElement('canvas');
    this.mid.width = this.midW;
    this.mid.height = this.midH;
    this.mctx = this.mid.getContext('2d', { willReadFrequently: true });

    this.stream = null;
    this.running = false;

    this.txSeq = 0;
    this.pending = []; // новые пакеты, ещё не ушедшие
    this.unacked = new Map(); // seq -> {bytes, sentAt, tries}
    this.txAckedBytes = 0;

    this.rxExpected = 0;
    this.rxOut = new Map(); // seq -> bytes (пришли раньше/позже)
    this.rxSeen = new Set(); // уже отданные выше
    this.rxCrcErrors = 0;
    this.rxBadFrames = 0;

    this.framesSent = 0;
    this.framesRead = 0;
    this.lastCtrl = 0;
    this.rtt = 0;
    this.t0 = performance.now();
  }

  start() {
    if (this.running) return;
    this.running = true;
    this.stream = this.canvas.captureStream(this.fps);
    for (const t of this.stream.getTracks()) {
      // «резкая деталь» = кодекам велено беречь чёткость, а не плавность
      try { t.contentHint = 'detail'; } catch {}
    }
    this.t0 = performance.now();
    this.txAt = performance.now();
    this.lastCtrl = 0;
    const loop = () => {
      if (!this.running) return;
      const now = performance.now();
      this.readFrame(now);
      if (now - this.txAt >= 1000 / this.fps) {
        this.txAt = now;
        this.txFrame(now);
      }
      requestAnimationFrame(loop);
    };
    requestAnimationFrame(loop);
  }

  stop() {
    this.running = false;
    if (this.stream) for (const t of this.stream.getTracks()) t.stop();
    this.stream = null;
  }

  /** Поставить байты в отправку. */
  send(bytes) {
    for (let off = 0; off < bytes.length; off += MAX_DATA - 2) {
      const chunk = bytes.subarray(off, Math.min(bytes.length, off + MAX_DATA - 2));
      const seq = this.txSeq % SEQ_MOD;
      this.txSeq++;
      const pkt = new Uint8Array(2 + chunk.length);
      pkt[0] = seq & 0xff;
      pkt[1] = (seq >> 8) & 0xff;
      pkt.set(chunk, 2);
      this.pending.push({ seq, bytes: pkt });
    }
  }

  // ---- отправка одного кадра
  txFrame(now) {
    // сначала подтверждения — без них отправитель не узнает, что дошло
    if (now - this.lastCtrl > CTRL_MS && this.rxExpected > 0) {
      this.lastCtrl = now;
      this.txCtrl(now);
      return;
    }
    let pkt = null;
    // что-то давно не подтвердилось — повторяем
    for (const [seq, u] of this.unacked) {
      if (now - u.sentAt > RTO_MS) { pkt = { seq, bytes: u.bytes, again: true }; break; }
    }
    if (!pkt && this.pending.length && this.unacked.size < WINDOW) {
      const p = this.pending.shift();
      pkt = { seq: p.seq, bytes: p.bytes, again: false };
    }
    if (!pkt && this.unacked.size) {
      let oldest = null;
      for (const [seq, u] of this.unacked) if (!oldest || u.sentAt < oldest.u.sentAt) oldest = { seq, u };
      pkt = { seq: oldest.seq, bytes: oldest.u.bytes, again: true };
    }
    if (!pkt) {
      // нечего слать: гасим кадр в чёрное, чтобы кодек не тратил битрейт
      this.ctx.fillStyle = '#000';
      this.ctx.fillRect(0, 0, W, H);
      return;
    }
    const prev = this.unacked.get(pkt.seq);
    this.unacked.set(pkt.seq, {
      bytes: pkt.bytes,
      sentAt: now,
      tries: (prev ? prev.tries : 0) + 1,
    });
    const bits = packFrame(KIND_DATA, pkt.seq, pkt.bytes);
    drawBits(this.sctx, bits, CELL);
    this.ctx.drawImage(this.small, 0, 0, W, H);
    this.framesSent++;
  }

  txCtrl(now) {
    // подтверждаем: «жду seq» + битовая карта того, что уже есть впереди
    const payload = new Uint8Array(5);
    payload[0] = this.rxExpected & 0xff;
    payload[1] = (this.rxExpected >> 8) & 0xff;
    for (let i = 0; i < 32; i++) {
      const seq = (this.rxExpected + 1 + i) % SEQ_MOD;
      if (this.rxOut.has(seq) || this.rxSeen.has(seq)) payload[2 + (i >> 3)] |= 1 << (i & 7);
    }
    const bits = packFrame(KIND_CTRL, this.rxExpected % SEQ_MOD, payload);
    drawBits(this.sctx, bits, CELL);
    this.ctx.drawImage(this.small, 0, 0, W, H);
  }

  // ---- приём одного кадра
  readFrame(now) {
    const v = this.video;
    if (!v || v.readyState < 2 || !v.videoWidth) return;
    this.mctx.drawImage(v, 0, 0, this.midW, this.midH);
    const img = this.mctx.getImageData(0, 0, this.midW, this.midH).data;
    const lum = readLum(img, MID_CELL);
    const f = unpackFrame(lum);
    this.framesRead++;
    if (!f) { this.rxBadFrames++; return; }
    if (f.kind === KIND_CTRL) { this.onCtrl(f, now); return; }
    this.onPacket(f, now);
  }

  onPacket(f, now) {
    const seq = f.payload[0] | (f.payload[1] << 8);
    if (seq !== f.seq) { this.rxBadFrames++; return; }
    const data = f.payload.subarray(2);
    if (this.rxSeen.has(seq)) return; // повтор
    const delta = (seq - this.rxExpected + SEQ_MOD) % SEQ_MOD;
    if (delta === 0) {
      this.deliver(seq, data);
      this.rxSeen.add(seq);
      this.rxExpected = (this.rxExpected + 1) % SEQ_MOD;
      // вытаскиваем то, что уже лежало впереди
      for (;;) {
        const nx = this.rxExpected;
        if (!this.rxOut.has(nx)) break;
        const b = this.rxOut.get(nx);
        this.rxOut.delete(nx);
        this.deliver(nx, b);
        this.rxSeen.add(nx);
        this.rxExpected = (nx + 1) % SEQ_MOD;
      }
      this.lastCtrl = 0; // подтвердим сразу
    } else if (delta < WINDOW * 2) {
      this.rxOut.set(seq, data);
      this.lastCtrl = 0;
    }
    void now;
  }

  deliver(seq, bytes) {
    this.onData(new Uint8Array(bytes));
    void seq;
  }

  onCtrl(f, now) {
    const ackSeq = f.payload[0] | (f.payload[1] << 8);
    const bm = f.payload.subarray(2);
    for (const [seq, u] of [...this.unacked]) {
      const delta = (seq - ackSeq + SEQ_MOD) % SEQ_MOD;
      let ok = false;
      if (delta === 0) ok = false; // ackSeq — первый НЕ полученный
      else if (delta > SEQ_MOD / 2) ok = true; // он позади ackSeq, значит дошёл
      else if (delta - 1 < 32) ok = (bm[(delta - 1) >> 3] & (1 << ((delta - 1) & 7))) !== 0;
      if (ok) {
        this.txAckedBytes += u.bytes.length;
        this.unacked.delete(seq);
        // простейшая оценка задержки: пакет уходил не позже, чем now
        this.rtt = this.rtt ? this.rtt * 0.9 + (now - u.sentAt) * 0.1 : now - u.sentAt;
      }
    }
    // сбрасываем кэш «уже отданных», чтобы карта не росла бесконечно
    if (this.rxSeen.size > 4096) this.rxSeen.clear();
  }

  stats() {
    const secs = Math.max(0.001, (performance.now() - this.t0) / 1000);
    return {
      outKBps: this.txAckedBytes / 1024 / secs,
      framesSent: this.framesSent,
      framesRead: this.framesRead,
      badFrames: this.rxBadFrames,
      inFlight: this.unacked.size,
      queued: this.pending.length,
      rtt: Math.round(this.rtt),
    };
  }
}

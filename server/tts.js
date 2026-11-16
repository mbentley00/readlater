'use strict';

const fs = require('fs');
const { spawn } = require('child_process');

// Server-side text-to-speech: synthesize an article to a single WAV using a
// Kokoro (or any OpenAI-compatible /audio/speech) endpoint, with per-paragraph
// time offsets so the app can keep paragraph-level position/resume/highlight.
//
// Configuration (fly secrets / env):
//   TTS_API_KEY   required to enable the feature
//   TTS_API_URL   default https://api.deepinfra.com/v1/openai/audio/speech
//   TTS_MODEL     default hexgrad/Kokoro-82M
//   TTS_VOICE     default af_bella
//   TTS_SAMPLE_RATE default 24000 (Kokoro's native rate)
//
// Pause shortening (Kokoro dwells at commas):
//   TTS_SHORTEN_PAUSES  '0' to disable; on by default
//   TTS_MAX_PAUSE_MS    longest silence to leave alone, default 260
//   TTS_PAUSE_DBFS      what counts as silence, default -42
// Audio is cached per article, so changing these only affects new synthesis —
// POST /api/articles/{id}/audio to force one to regenerate.

const DEFAULT_URL = 'https://api.deepinfra.com/v1/openai/audio/speech';
const MAX_CHUNK_CHARS = 1000; // keep each API call well within provider limits

const cfg = () => ({
  url: process.env.TTS_API_URL || DEFAULT_URL,
  key: process.env.TTS_API_KEY || '',
  model: process.env.TTS_MODEL || 'hexgrad/Kokoro-82M',
  voice: process.env.TTS_VOICE || 'af_bella',
  sampleRate: parseInt(process.env.TTS_SAMPLE_RATE || '24000', 10),
});

const enabled = () => !!cfg().key;

// Post-process to shorten Kokoro's over-long pauses. OFF by default — the
// silenceremove approach clipped word onsets/tails; opt in with TTS_CAP_SILENCE=1.
const CAP_SILENCE = process.env.TTS_CAP_SILENCE === '1';
const SIL_THRESHOLD = process.env.TTS_SILENCE_THRESHOLD || '-40dB';
const SIL_DURATION = process.env.TTS_SILENCE_DURATION || '0.30'; // trim pauses longer than this (s)
const SIL_KEEP = process.env.TTS_SILENCE_KEEP || '0.20';         // ...down toward this (s)

// Titles before a name, spelled out so no engine treats the period as a
// sentence end (NYT writes "Mr. Obama said" constantly). Keep in sync with
// TITLE_WORDS in android TtsService.kt.
const TITLE_WORDS = {
  Mr: 'Mister', Mrs: 'Missus', Ms: 'Miz', Dr: 'Doctor', Prof: 'Professor',
  Rev: 'Reverend', Gen: 'General', Sen: 'Senator', Rep: 'Representative',
  Gov: 'Governor', Lt: 'Lieutenant', Sgt: 'Sergeant', Col: 'Colonel', Capt: 'Captain',
};
const TITLE_RE = new RegExp(`\\b(${Object.keys(TITLE_WORDS).join('|')})\\.(?=\\s+(?:[A-Z]|and\\b|&))`, 'g');

/** Normalize text so TTS doesn't read a full-stop pause inside names and
 *  titles — e.g. the "D." in "John D. Rockefeller" or "Dr." / "Mr.". Sentence
 *  periods and initialisms like "U.S." are left intact. */
function normalizeForTts(text) {
  let t = String(text);
  // Middle initial after a capitalized first name, before another capitalized
  // word: drop just that period. Repeated for "John D. E. Smith".
  for (let i = 0; i < 3; i++) {
    t = t.replace(/\b([A-Z][a-z]+)\s+([A-Z])\.(\s+["'A-Z])/g, '$1 $2$3');
  }
  // Titles before a name ("Mr. Obama", "Mr. and Mrs. Smith") → full words.
  t = t.replace(TITLE_RE, (_, abbr) => TITLE_WORDS[abbr]);
  // Gender-neutral "Mx." has no common spelling — just drop its period.
  t = t.replace(/\bMx\.(?=\s+[A-Z])/g, 'Mx');
  // "Jr." / "Sr." mid-sentence ("King Jr. said"); keep the period when a new
  // sentence follows ("...Jr. He") so that pause survives.
  t = t.replace(/\b(Jr|Sr)\.(?=\s+[a-z0-9,])/g, '$1');
  return t;
}

// ---- article → ordered paragraph strings ------------------------------------

const decodeEntities = (s) => String(s)
  .replace(/&nbsp;/g, ' ').replace(/&amp;/g, '&').replace(/&lt;/g, '<')
  .replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&#39;|&apos;/g, "'")
  .replace(/&#(\d+);/g, (_, n) => String.fromCharCode(parseInt(n, 10)));

// Caption rules — mirror android HtmlParser.kt (CAPTION_MAX, CREDIT_MAX,
// creditLead, creditTail) so server audio and the app skip the same blocks and
// paragraph mapping stays 1:1.
const CAPTION_MAX = 500;
const CREDIT_MAX = 200;
const CREDIT_LEAD = /^(photo(graph)?s?|image|illustration|artwork|picture|video|map|chart|graphic|credit|source|courtesy)\b\s*(by\b|:|credit\b|courtesy\b|of\b)/i;
const CREDIT_TAIL = /(getty images|reuters|associated press|ap photo|shutterstock|alamy|afp|epa(-efe)?|bloomberg|pa images|nurphoto|redux|contributor)\s*[).]?$/i;
const WRAPPED_INLINE = /^\s*<(em|i|small|cite)\b[^>]*>((?:(?!<\/\1\s*>)[\s\S])*)<\/\1\s*>\s*$/i;

const isCredit = (text) => text.length <= CREDIT_MAX && (CREDIT_LEAD.test(text) || CREDIT_TAIL.test(text));
const normCap = (s) => String(s).toLowerCase().replace(/\s+/g, ' ').trim().replace(/^[.\s]+|[.\s]+$/g, '');

/** Is this text block a caption for the image just before it (outside any figure)? */
function isLooseCaption(text, inner, prev) {
  if (text.length > CAPTION_MAX) return false;
  if (prev.type === 'caption') return isCredit(text);
  if (prev.type !== 'img') return false;
  const alt = normCap(prev.alt);
  const t = normCap(text);
  return (alt.length >= 12 && t.length >= 12 && (t.includes(alt) || alt.includes(t))) ||
    isCredit(text) ||
    (text.length <= 300 && WRAPPED_INLINE.test(inner));
}

/** Extract speakable paragraphs from article HTML in document order. Mirrors
 *  the kinds of blocks the reader speaks (paragraphs, headings, quotes, list
 *  items); images, image captions/credits and empty blocks are skipped. */
function paragraphsOf(article) {
  const html = String(article.html || '');
  if (!html) {
    // fall back to blank-line-separated plain text
    return String(article.textContent || '')
      .split(/\n\s*\n+/).map((s) => s.replace(/\s+/g, ' ').trim()).filter(Boolean);
  }
  // drop non-content blocks entirely
  const cleaned = html
    .replace(/<(script|style|head|noscript|svg|template)\b[\s\S]*?<\/\1\s*>/gi, ' ')
    .replace(/<!--[\s\S]*?-->/g, ' ')
    // A figcaption is one caption block, whatever it nests.
    .replace(/<figcaption\b[^>]*>([\s\S]*?)<\/figcaption\s*>/gi,
      (_, inner) => `<p data-cap>${inner.replace(/<[^>]+>/g, ' ')}</p>`)
    // Text inside a figure that holds a picture is that picture's caption.
    .replace(/<figure\b[\s\S]*?<\/figure\s*>/gi, (fig) => (/<(img|picture|video)\b/i.test(fig)
      ? fig.replace(/<(p|li)\b(?![^>]*data-cap)/gi, '<$1 data-cap')
      : fig));
  const out = [];
  const re = /<(p|h[1-6]|blockquote|li)\b([^>]*)>([\s\S]*?)<\/\1>/gi;
  let m;
  let lastEnd = 0;
  let prev = { type: 'text' };
  while ((m = re.exec(cleaned)) !== null) {
    const [, tag, attrs, inner] = m;
    const text = decodeEntities(inner.replace(/<[^>]+>/g, ' ')).replace(/\s+/g, ' ').trim();
    if (!text) continue; // e.g. a <p> wrapping only an <img>: left in the next gap
    const imgs = [...cleaned.slice(lastEnd, m.index).matchAll(/<img\b[^>]*>/gi)]
      .filter((i) => /\ssrc\s*=\s*["']?[^"'\s>]/i.test(i[0]));
    if (imgs.length) {
      const alt = /\salt\s*=\s*(?:"([^"]*)"|'([^']*)')/i.exec(imgs[imgs.length - 1][0]);
      prev = { type: 'img', alt: alt ? decodeEntities(alt[1] ?? alt[2]) : '' };
    }
    lastEnd = re.lastIndex;
    const para = /^(p|li)$/i.test(tag);
    const caption = para && (
      ((/data-cap/.test(attrs) || /class\s*=\s*["'][^"']*(^|[\s_-])(caption|credits?)([\s_-]|["'])/i.test(attrs)) && text.length <= CAPTION_MAX) ||
      isLooseCaption(text, inner, prev));
    prev = { type: caption ? 'caption' : 'text' };
    if (!caption) out.push(text);
  }
  if (!out.length) {
    const text = decodeEntities(cleaned.replace(/<[^>]+>/g, ' ')).replace(/\s+/g, ' ').trim();
    if (text) out.push(text);
  }
  return out;
}

/** Split a long paragraph into <=MAX_CHUNK_CHARS pieces at sentence bounds. */
function chunkText(text, max = MAX_CHUNK_CHARS) {
  if (text.length <= max) return [text];
  const sentences = text.match(/[^.!?]+[.!?]+[\s]*|[^.!?]+$/g) || [text];
  const chunks = [];
  let cur = '';
  for (const s of sentences) {
    if (cur && cur.length + s.length > max) { chunks.push(cur.trim()); cur = ''; }
    cur += s;
  }
  if (cur.trim()) chunks.push(cur.trim());
  return chunks;
}

// ---- WAV helpers ------------------------------------------------------------

/** Return the PCM data (Buffer) from a WAV file buffer, plus its sample rate. */
function pcmOf(wav) {
  if (wav.length < 44 || wav.toString('ascii', 0, 4) !== 'RIFF') {
    throw new Error('not a WAV response');
  }
  let sampleRate = 24000;
  let off = 12;
  let data = null;
  while (off + 8 <= wav.length) {
    const id = wav.toString('ascii', off, off + 4);
    const size = wav.readUInt32LE(off + 4);
    if (id === 'fmt ') sampleRate = wav.readUInt32LE(off + 12);
    else if (id === 'data') { data = wav.slice(off + 8, off + 8 + size); break; }
    off += 8 + size + (size & 1);
  }
  if (!data) throw new Error('WAV data chunk not found');
  return { pcm: data, sampleRate };
}

function wavHeader(pcmLen, sampleRate) {
  const h = Buffer.alloc(44);
  h.write('RIFF', 0); h.writeUInt32LE(36 + pcmLen, 4); h.write('WAVE', 8);
  h.write('fmt ', 12); h.writeUInt32LE(16, 16); h.writeUInt16LE(1, 20); // PCM
  h.writeUInt16LE(1, 22); // mono
  h.writeUInt32LE(sampleRate, 24);
  h.writeUInt32LE(sampleRate * 2, 28); // byte rate (mono 16-bit)
  h.writeUInt16LE(2, 32); h.writeUInt16LE(16, 34);
  h.write('data', 36); h.writeUInt32LE(pcmLen, 40);
  return h;
}

// ---- pause shortening -------------------------------------------------------
//
// Kokoro leaves a long pause at every comma. ffmpeg's `silenceremove` can cut
// them, but it trims from the *edges* of each silent run, which eats the tail
// of the preceding word and the onset of the next — that's why TTS_CAP_SILENCE
// exists and is off.
//
// Instead: find each run of near-silence and, if it is longer than the cap,
// delete from its MIDDLE, keeping equal halves at both ends. The decay out of a
// word and the onset into the next are preserved exactly; only dead air in the
// centre disappears. Both splice points sit deep in sub-threshold audio, and a
// short crossfade guarantees no step discontinuity (click).

const SHORTEN_PAUSES = process.env.TTS_SHORTEN_PAUSES !== '0'; // on by default
const MAX_PAUSE_MS = parseInt(process.env.TTS_MAX_PAUSE_MS || '260', 10);
const PAUSE_DBFS = parseFloat(process.env.TTS_PAUSE_DBFS || '-42'); // "silence" ceiling
const FRAME_MS = 10;   // analysis granularity
const XFADE_MS = 3;    // blend across each splice

/**
 * Shrink every silent run longer than maxPauseMs down to maxPauseMs.
 * Pure function over 16-bit mono PCM; returns the input untouched when there is
 * nothing to do, so callers can pass it through unconditionally.
 */
function shortenPauses(pcm, sampleRate, {
  maxPauseMs = MAX_PAUSE_MS, dbfs = PAUSE_DBFS, frameMs = FRAME_MS, xfadeMs = XFADE_MS,
} = {}) {
  const samples = Math.floor(pcm.length / 2);
  const frame = Math.max(1, Math.round((sampleRate * frameMs) / 1000));
  const maxPauseSamples = Math.round((sampleRate * maxPauseMs) / 1000);
  if (samples < frame * 2 || maxPauseSamples <= 0) return pcm;

  const threshold = 32767 * Math.pow(10, dbfs / 20);
  const peakAt = (i) => Math.abs(pcm.readInt16LE(i * 2));

  // Classify each frame as silent / loud by its peak.
  const frames = Math.floor(samples / frame);
  const silent = new Uint8Array(frames);
  for (let f = 0; f < frames; f++) {
    let peak = 0;
    for (let i = f * frame; i < (f + 1) * frame; i++) {
      const v = peakAt(i);
      if (v > peak) peak = v;
      if (peak > threshold) break;
    }
    silent[f] = peak <= threshold ? 1 : 0;
  }

  // Walk silent runs, keeping the outer halves of any that exceed the cap.
  const keep = []; // [startSample, endSample) ranges to retain, in order
  let cursor = 0;
  let f = 0;
  while (f < frames) {
    if (!silent[f]) { f++; continue; }
    let end = f;
    while (end < frames && silent[end]) end++;
    const runStart = f * frame;
    const runEnd = end * frame;
    const runLen = runEnd - runStart;
    if (runLen > maxPauseSamples) {
      const half = Math.floor(maxPauseSamples / 2);
      keep.push([cursor, runStart + half]);       // ...speech + decay into the pause
      cursor = runEnd - (maxPauseSamples - half); // onset out of the pause + speech...
    }
    f = end;
  }
  if (!keep.length) return pcm; // no run exceeded the cap
  keep.push([cursor, samples]);

  const total = keep.reduce((n, [a, b]) => n + (b - a), 0);
  const out = Buffer.alloc(total * 2);
  const seams = [];
  let w = 0;
  for (let k = 0; k < keep.length; k++) {
    const [a, b] = keep[k];
    for (let i = a; i < b; i++) out.writeInt16LE(pcm.readInt16LE(i * 2), (w + i - a) * 2);
    w += b - a;
    if (k < keep.length - 1) seams.push({ at: w, before: b - a, after: keep[k + 1][1] - keep[k + 1][0] });
  }

  // Ramp down into each seam and back up out of it. Both sides are already
  // sub-threshold, so this removes the step without audibly ducking speech.
  const xfade = Math.max(1, Math.round((sampleRate * xfadeMs) / 1000));
  for (const { at, before, after } of seams) {
    const n = Math.min(xfade, before, after);
    for (let i = 0; i < n; i++) {
      const outIdx = (at - n + i) * 2;
      out.writeInt16LE(Math.round(out.readInt16LE(outIdx) * (1 - i / n)), outIdx);
      const inIdx = (at + i) * 2;
      out.writeInt16LE(Math.round(out.readInt16LE(inIdx) * (i / n)), inIdx);
    }
  }
  return out;
}

// ---- synthesis --------------------------------------------------------------

// One request should take seconds; a stalled one must not hold the
// single-flight queue (and the phone waiting on it) forever.
const CHUNK_TIMEOUT_MS = 60_000;
const CHUNK_ATTEMPTS = 3;
// Requests in flight at once for one article (env TTS_CONCURRENCY).
const TTS_CONCURRENCY = Math.max(1, parseInt(process.env.TTS_CONCURRENCY || '8', 10) || 8);

async function synthChunk(text) {
  let lastErr;
  for (let attempt = 1; attempt <= CHUNK_ATTEMPTS; attempt++) {
    try {
      return await synthChunkOnce(text);
    } catch (e) {
      lastErr = e;
      // A 4xx (bad key, no balance, bad input) won't fix itself on retry.
      if (/^tts api 4\d\d/.test(e.message) && !/^tts api 429/.test(e.message)) throw e;
      if (attempt < CHUNK_ATTEMPTS) await new Promise((r) => setTimeout(r, 2000 * attempt));
    }
  }
  throw lastErr;
}

async function synthChunkOnce(text) {
  const c = cfg();
  let resp;
  try {
    resp = await fetch(c.url, {
      method: 'POST',
      headers: { Authorization: `Bearer ${c.key}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ model: c.model, voice: c.voice, input: text, response_format: 'wav' }),
      signal: AbortSignal.timeout(CHUNK_TIMEOUT_MS),
    });
  } catch (e) {
    throw new Error(e.name === 'TimeoutError' ? `tts api timed out after ${CHUNK_TIMEOUT_MS / 1000}s` : `tts api: ${e.message}`);
  }
  if (!resp.ok) {
    throw new Error(`tts api ${resp.status}: ${(await resp.text()).slice(0, 200)}`);
  }
  const buf = Buffer.from(await resp.arrayBuffer());
  // Punctuation-only / trivial input can yield an empty 200 — skip it rather
  // than fail the whole article.
  if (buf.length === 0) return null;
  // Otherwise a non-WAV body is a genuine error — surface exactly what came
  // back (a JSON error, base64 wrapper, etc.) so it's diagnosable.
  if (buf.length < 44 || buf.toString('ascii', 0, 4) !== 'RIFF') {
    const ct = resp.headers.get('content-type') || '?';
    const snippet = buf.toString('utf8', 0, 200).replace(/\s+/g, ' ');
    throw new Error(`non-WAV response (ct=${ct}, ${buf.length}B, chars=${text.length}): ${snippet}`);
  }
  return buf;
}

/**
 * Synthesize a whole article. Returns { wav, sampleRate, durationMs,
 * paragraphOffsetsMs } where paragraphOffsetsMs[i] is the start time of
 * paragraph i (paragraphOffsetsMs.length === number of spoken paragraphs).
 */
/** Spoken preamble: title, author, publisher — announced before the article. */
function articleIntro(article) {
  const parts = [];
  const title = String(article.title || '').trim();
  const byline = String(article.byline || '').trim();
  const site = String(article.siteName || '').trim();
  if (title) parts.push(title.replace(/[.\s]+$/, '') + '.');
  if (byline) parts.push(/^by\s/i.test(byline) ? `${byline}.` : `By ${byline}.`);
  if (site) parts.push(`From ${site}.`);
  return parts.join(' ');
}

/**
 * Synthesize a whole article to an audio file. The audio goes through disk,
 * never memory: an hour-long article is ~170 MB of PCM, and holding it (plus
 * the copies a concat and a WAV wrap make) is more than the whole VM has —
 * node was OOM-killed at the finish line, and the restart forgot the job, so
 * the phone's next poll started it over. [workBase] is a path prefix for the
 * scratch and output files ('<workBase>.pcm', '<workBase>.opus|.wav').
 * Returns { file, format, mime, size, sampleRate, durationMs,
 * paragraphOffsetsMs, voice }; the caller moves [file] into place.
 */
async function synthesizeArticle(article, workBase, onProgress) {
  const paragraphs = paragraphsOf(article);
  if (!paragraphs.length) throw new Error('no speakable text');
  // Announce the article: prepend the intro to the first paragraph (keeps the
  // paragraph count 1:1 with the reader so highlight/position mapping holds).
  const intro = articleIntro(article);
  if (intro) paragraphs[0] = `${intro} ${paragraphs[0]}`;
  const c = cfg();
  const paragraphOffsetsMs = [];
  let totalBytes = 0;
  let sampleRate = c.sampleRate;
  const bytesToMs = (bytes) => Math.round((bytes / 2) / sampleRate * 1000); // mono 16-bit

  const pcmPath = `${workBase}.pcm`;
  const cleanup = (...files) => { for (const f of files) { try { fs.unlinkSync(f); } catch {} } };
  // Every request up front, in order. Skip chunks with nothing to say (empty,
  // or punctuation/symbols only) — those return empty audio and break the request.
  const paraChunks = paragraphs.map((para) => chunkText(normalizeForTts(para))
    .map((chunk) => chunk.trim())
    .filter((text) => text && /[\p{L}\p{N}]/u.test(text)));
  const texts = paraChunks.flat();
  // Each request takes ~20 s for a minute of speech, so one at a time is only
  // ~3x real time — an hour-long article took ~20 minutes. Keep TTS_CONCURRENCY
  // requests in flight and consume them in order; only that window of audio
  // is ever held in memory.
  const pending = new Array(texts.length);
  let launched = 0;
  let consumed = 0;
  const launch = () => {
    while (launched < texts.length && launched < consumed + TTS_CONCURRENCY) {
      const p = synthChunk(texts[launched]);
      p.catch(() => {}); // surfaced when awaited; stops an unhandled rejection after an earlier failure
      pending[launched++] = p;
    }
  };
  const nextWav = async () => {
    launch();
    const wav = await pending[consumed];
    pending[consumed++] = null;
    launch();
    return wav;
  };

  const fd = fs.openSync(pcmPath, 'w');
  try {
    for (let i = 0; i < paragraphs.length; i++) {
      // The offset is recorded BEFORE the paragraph's audio, using the running
      // (already silence-capped) byte total, so highlight/resume stay accurate.
      paragraphOffsetsMs.push(bytesToMs(totalBytes));
      const paraParts = [];
      let paraSr = sampleRate;
      for (let k = 0; k < paraChunks[i].length; k++) {
        const wav = await nextWav();
        if (!wav) continue; // provider returned empty audio for this chunk
        const { pcm, sampleRate: sr } = pcmOf(wav);
        paraSr = sr; sampleRate = sr;
        paraParts.push(pcm);
      }
      let paraPcm = Buffer.concat(paraParts);
      if (paraPcm.length && SHORTEN_PAUSES) {
        try { paraPcm = shortenPauses(paraPcm, paraSr); } catch (e) { /* keep raw audio */ }
      } else if (paraPcm.length && CAP_SILENCE) {
        // legacy ffmpeg path, kept behind its env flag
        const capped = await capSilence(Buffer.concat([wavHeader(paraPcm.length, paraSr), paraPcm]));
        if (capped !== null) { try { paraPcm = pcmOf(capped).pcm; } catch (e) { /* keep raw */ } }
      }
      if (paraPcm.length) fs.writeSync(fd, paraPcm);
      totalBytes += paraPcm.length;
      if (onProgress) onProgress(i + 1, paragraphs.length);
    }
  } catch (e) {
    fs.closeSync(fd);
    cleanup(pcmPath);
    throw e;
  }
  fs.closeSync(fd);

  // Compress to Opus (~10x smaller) for storage + download. Falls back to a
  // raw WAV if ffmpeg is unavailable or fails, so nothing breaks.
  let file = `${workBase}.opus`;
  let format = 'opus';
  let mime = 'audio/ogg';
  try {
    await encodeOpusFile(pcmPath, sampleRate, file);
  } catch (e) {
    console.error(`opus encode failed, storing WAV: ${e.message}`);
    cleanup(file);
    file = `${workBase}.wav`;
    format = 'wav';
    mime = 'audio/wav';
    try {
      await pcmFileToWav(pcmPath, sampleRate, totalBytes, file);
    } catch (e2) {
      cleanup(pcmPath, file);
      throw e2;
    }
  }
  cleanup(pcmPath);

  return {
    file,
    format,
    mime,
    size: fs.statSync(file).size,
    sampleRate,
    durationMs: bytesToMs(totalBytes),
    paragraphOffsetsMs,
    voice: c.voice,
  };
}

/** Raw mono 16-bit PCM file -> Opus-in-Ogg file, all on disk. */
function encodeOpusFile(pcmPath, sampleRate, outPath) {
  return new Promise((resolve, reject) => {
    const ff = spawn('ffmpeg', [
      '-hide_banner', '-loglevel', 'error', '-y',
      '-f', 's16le', '-ar', String(sampleRate), '-ac', '1', '-i', pcmPath,
      '-c:a', 'libopus', '-b:a', '28k', '-ar', '24000', '-ac', '1',
      '-f', 'ogg', outPath,
    ], { stdio: ['ignore', 'ignore', 'pipe'] });
    const err = [];
    ff.stderr.on('data', (c) => err.push(c));
    ff.on('error', reject); // e.g. ffmpeg not installed
    ff.on('close', (code) => {
      let size = 0;
      try { size = fs.statSync(outPath).size; } catch {}
      if (code === 0 && size > 0) resolve();
      else reject(new Error(`ffmpeg exit ${code}: ${Buffer.concat(err).toString().slice(0, 200)}`));
    });
  });
}

/** Raw PCM file -> WAV file (header + streamed copy). */
function pcmFileToWav(pcmPath, sampleRate, pcmLen, outPath) {
  fs.writeFileSync(outPath, wavHeader(pcmLen, sampleRate));
  return new Promise((resolve, reject) => {
    const out = fs.createWriteStream(outPath, { flags: 'a' });
    out.on('error', reject);
    out.on('finish', resolve);
    fs.createReadStream(pcmPath).on('error', reject).pipe(out);
  });
}

/** Shorten over-long silences in a WAV via ffmpeg's silenceremove, so the
 *  synthesized speech doesn't drag at commas/sentence ends. Returns the input
 *  unchanged if ffmpeg is missing or the filter fails. */
function capSilence(wav) {
  return new Promise((resolve) => {
    const ff = spawn('ffmpeg', [
      '-hide_banner', '-loglevel', 'error', '-i', 'pipe:0',
      '-af', `silenceremove=stop_periods=-1:stop_threshold=${SIL_THRESHOLD}:stop_duration=${SIL_DURATION}:stop_silence=${SIL_KEEP}`,
      '-f', 'wav', 'pipe:1',
    ]);
    const out = [];
    ff.stdout.on('data', (c) => out.push(c));
    ff.on('error', () => resolve(wav)); // ffmpeg not installed → passthrough
    ff.on('close', (code) => {
      const buf = Buffer.concat(out);
      resolve(code === 0 && buf.length > 44 ? buf : wav);
    });
    ff.stdin.on('error', () => {});
    ff.stdin.end(wav);
  });
}

/** Encode a WAV buffer to Opus-in-Ogg via ffmpeg (24 kHz mono, ~28 kbps). */
function encodeOpus(wav) {
  return new Promise((resolve, reject) => {
    const ff = spawn('ffmpeg', [
      '-hide_banner', '-loglevel', 'error',
      '-i', 'pipe:0',
      '-c:a', 'libopus', '-b:a', '28k', '-ar', '24000', '-ac', '1',
      '-f', 'ogg', 'pipe:1',
    ]);
    const out = [];
    const err = [];
    ff.stdout.on('data', (c) => out.push(c));
    ff.stderr.on('data', (c) => err.push(c));
    ff.on('error', reject); // e.g. ffmpeg not installed
    ff.on('close', (code) => {
      if (code === 0 && out.length) resolve(Buffer.concat(out));
      else reject(new Error(`ffmpeg exit ${code}: ${Buffer.concat(err).toString().slice(0, 200)}`));
    });
    ff.stdin.on('error', () => {}); // ignore EPIPE if ffmpeg dies early
    ff.stdin.write(wav);
    ff.stdin.end();
  });
}

// ---- streaming: the article as short segments, each synthesized on its own ---
//
// Making the whole article before anything plays takes minutes for a long
// one. Streamed, the phone asks for segment after segment and the first sound
// needs only the first segment. A segment is a run of whole sentences inside
// one paragraph; a paragraph's FIRST segment is kept short, because that is
// where playback starts (the top, or a resume/jump to a paragraph).

const SEG_FIRST_CHARS = 220;
const SEG_CHARS = 480;

/** [{ p, text }] in speaking order; p is the paragraphsOf() index. Every
 *  segment has something to say. */
function segmentsOf(article) {
  const paragraphs = paragraphsOf(article);
  const intro = articleIntro(article);
  if (paragraphs.length && intro) paragraphs[0] = `${intro} ${paragraphs[0]}`;
  const out = [];
  paragraphs.forEach((para, p) => {
    const text = normalizeForTts(para);
    const pieces = chunkText(text, SEG_FIRST_CHARS);
    // Short first piece, then regroup the rest into fuller segments.
    const first = pieces.shift();
    const rest = pieces.length ? chunkText(pieces.join(' '), SEG_CHARS) : [];
    for (const t of [first, ...rest]) {
      const s = String(t || '').trim();
      if (s && /[\p{L}\p{N}]/u.test(s)) out.push({ p, text: s });
    }
  });
  return { paragraphs: paragraphs.length, segments: out };
}

/** Trim near-silence at the edges of [pcm] down to [leadMs] / [tailMs], so
 *  segments played back to back join with a natural pause, not two. */
function trimEdges(pcm, sampleRate, leadMs, tailMs, dbfs = PAUSE_DBFS) {
  const samples = Math.floor(pcm.length / 2);
  const threshold = 32767 * Math.pow(10, dbfs / 20);
  let a = 0;
  while (a < samples && Math.abs(pcm.readInt16LE(a * 2)) <= threshold) a++;
  let b = samples;
  while (b > a && Math.abs(pcm.readInt16LE((b - 1) * 2)) <= threshold) b--;
  if (a >= b) return pcm; // all quiet: leave it
  const lead = Math.round((sampleRate * leadMs) / 1000);
  const tail = Math.round((sampleRate * tailMs) / 1000);
  const start = Math.max(0, a - lead);
  const end = Math.min(samples, b + tail);
  return pcm.subarray(start * 2, end * 2);
}

/** One segment → Opus bytes. [paraEnd]: the last segment of its paragraph,
 *  which keeps a longer tail (the paragraph break). */
async function synthSegment(text, { paraEnd = false } = {}) {
  const wav = await synthChunk(text);
  if (!wav) throw new Error('empty audio');
  let { pcm, sampleRate } = pcmOf(wav);
  if (SHORTEN_PAUSES) { try { pcm = shortenPauses(pcm, sampleRate); } catch { /* keep raw */ } }
  pcm = trimEdges(pcm, sampleRate, 40, paraEnd ? 420 : 200);
  const opus = await encodeOpus(Buffer.concat([wavHeader(pcm.length, sampleRate), pcm]));
  return { opus, durationMs: Math.round((pcm.length / 2) / sampleRate * 1000) };
}

module.exports = {
  enabled, paragraphsOf, synthesizeArticle, encodeOpus, encodeOpusFile, cfg, shortenPauses, normalizeForTts,
  segmentsOf, synthSegment, trimEdges,
};

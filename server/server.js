#!/usr/bin/env node
/**
 * ReadLater sync server — Node.js (>=18) + SQLite (better-sqlite3, FTS5).
 *
 * Stores articles + highlights pushed by the Firefox extension and serves
 * them to the Android app and to a built-in web reader. Data lives in
 * <data dir>/readlater.db (override the directory with READLATER_DATA_DIR).
 * A legacy JSON store (db.json) is imported automatically on first start.
 *
 * Accounts: users sign up at /signup (disable with READLATER_ALLOW_SIGNUP=0).
 * Every account has its own API token (shown on /settings) for the Firefox
 * extension and Android app, its own private email-in alias, and its own
 * articles/highlights.
 *
 * Auth: /api requests send  Authorization: Bearer <token>  (or, from the
 * web UI, the session cookie). Legacy single-token deployments: the token
 * from READLATER_TOKEN / <data dir>/token.txt is adopted as the API token
 * of the FIRST account created, along with any pre-account articles.
 *
 * Run:  node server.js            (listens on 0.0.0.0:8090, override PORT)
 */
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const web = require('./web');
const { open, hostOf } = require('./db');
const llm = require('./llm');
const topics = require('./topics');
const { extractReadable } = require('./extract');
const pdf = require('./pdf');
const epub = require('./epub');
const mobi = require('./mobi');
const photo = require('./photo');
const transcribe = require('./transcribe');
const feeds = require('./feeds');
const tts = require('./tts');
const ttsStream = require('./ttsstream');
const inbound = require('./inbound');
const skip = require('./skip');
const { emailToCleanHtml } = require('./email');
const { reparse, textOf } = require('./reparse');
const youtube = require('./youtube');
const sleepSources = require('./sleep');

// Cap raw source we keep for reparse/"view original" so a single huge message
// can't blow the data volume. Big enough for any real newsletter or page.
const SOURCE_CAP = 3 * 1024 * 1024;

// Uploaded PDFs/EPUBs are held in memory while they parse, on a 512MB VM.
// A book is a few MB; this leaves room for one that is unusually image-heavy
// without letting an upload take the process down.
const IMPORT_MAX_BYTES = 50 * 1024 * 1024;
// A document sent to /import/file, whose kind isn't known until it is here.
const SNIFFED_DOC_MAX_BYTES = 100 * 1024 * 1024;
// Audio gets more room: a three-hour podcast at 128 kbps is ~165 MB. Always
// streamed to disk and read from there, never held in memory.
// ShareUploadService.MAX_AUDIO_BYTES in the Android app matches this.
const AUDIO_IMPORT_MAX_BYTES = 200 * 1024 * 1024;

/**
 * Which document format an uploaded buffer holds, from its bytes rather than
 * its filename or Content-Type — the uploader shouldn't have to be right about
 * either. Returns 'pdf', 'epub', 'mobi', 'audio', or null.
 */
function sniffDocument(buf) {
  if (buf.length >= 5 && buf.subarray(0, 5).toString('latin1') === '%PDF-') return 'pdf';
  // EPUB is a ZIP. Distinguish it from any other ZIP by the mimetype entry the
  // spec puts first (uncompressed, at a fixed offset), falling back to the
  // container path, which appears in every EPUB's central directory.
  if (buf.length >= 4 && buf.readUInt32LE(0) === 0x04034b50) {
    if (buf.subarray(30, 60).toString('latin1').startsWith('mimetypeapplication/epub+zip')) return 'epub';
    if (buf.includes('META-INF/container.xml')) return 'epub';
  }
  // MOBI: a PalmDB file whose type/creator, at a fixed offset, is BOOKMOBI.
  if (mobi.isMobi(buf)) return 'mobi';
  // Audio (a downloaded podcast episode shared out of the player): MP3 by ID3
  // tag or bare frame sync, M4A/AAC by the ftyp box, plus Ogg / WAV / FLAC.
  if (buf.length >= 12) {
    const tag3 = buf.toString('latin1', 0, 3);
    const tag4 = buf.toString('latin1', 0, 4);
    if (tag3 === 'ID3' || tag4 === 'OggS' || tag4 === 'fLaC') return 'audio';
    if (tag4 === 'RIFF' && buf.toString('latin1', 8, 12) === 'WAVE') return 'audio';
    if (buf.toString('latin1', 4, 8) === 'ftyp') return 'audio';
    if (buf[0] === 0xff && (buf[1] & 0xe0) === 0xe0 && (buf[1] & 0x06) !== 0) return 'audio'; // raw MPEG audio frame
  }
  return null;
}

// Browser-like headers. Many publishers sit behind bot filters (Cloudflare,
// Akamai) that answer 429/403 to an obvious bot UA or a request with no
// Accept-Language — e.g. aeon.co serves 200 only when both a real UA and
// Accept-Language are present. Since we're fetching an article the user
// explicitly asked to save, present as a normal browser so the read succeeds.
const FETCH_HEADERS = {
  'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36',
  Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
  'Accept-Language': 'en-US,en;q=0.9',
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * Fetch a page, following redirects and returning the final URL after them.
 *
 * Email newsletters wrap every article link in a tracking redirector (Mailchimp
 * list-manage, Substack, Beehiiv, …). Those endpoints 302 to the real article
 * but rate-limit hard — under load they answer 429 *instead of* the redirect,
 * so a save that lands on the wrong side of a throttle looks permanently
 * un-fetchable. Retry 429/503 (honouring Retry-After) to ride out the throttle,
 * and hand back `finalUrl` so callers can canonicalise away the tracker link and
 * never hit it again.
 */
async function fetchPage(url) {
  let status = 0;
  let finalUrl = url; // last URL fetch resolved to — a redirect may have moved us
  for (let attempt = 0; attempt < 3; attempt++) {
    const resp = await fetch(url, { headers: FETCH_HEADERS, redirect: 'follow', signal: AbortSignal.timeout(25000) });
    if (resp.url) finalUrl = resp.url;
    if (resp.ok) {
      const html = (await resp.text()).slice(0, SOURCE_CAP);
      return { ok: true, status: resp.status, html, finalUrl };
    }
    status = resp.status;
    if ((resp.status === 429 || resp.status === 503) && attempt < 2) {
      const ra = parseInt(resp.headers.get('retry-after') || '', 10);
      await sleep(Number.isFinite(ra) ? Math.min(Math.max(ra, 1), 10) * 1000 : (attempt + 1) * 1500);
      continue;
    }
    break;
  }
  // Even on failure, finalUrl may be the publisher's real article (the tracker
  // redirected, the destination then errored) — worth adopting so a retry skips
  // the tracker. It stays the tracker only when the tracker itself refused.
  return { ok: false, status, html: '', finalUrl };
}

/** Fetch a page's HTML (shared by save-by-URL, reparse and "view original"). */
async function fetchPageHtml(url) {
  const r = await fetchPage(url);
  if (!r.ok) throw new Error(`HTTP ${r.status}`);
  return r.html;
}

const PORT = parseInt(process.env.PORT || '8090', 10);
const DATA_DIR = process.env.READLATER_DATA_DIR || path.join(__dirname, 'data');
const TOKEN_FILE = path.join(DATA_DIR, 'token.txt');
const APK_FILE = path.join(DATA_DIR, 'app.apk');
const APK_META_FILE = path.join(DATA_DIR, 'app-apk.json');
const EXT_XPI_FILE = path.join(DATA_DIR, 'earmark.xpi'); // signed Firefox extension
const EXT_META_FILE = path.join(DATA_DIR, 'earmark-xpi.json');
const MAX_BODY = 10 * 1024 * 1024; // 10 MB per request
const ALLOW_SIGNUP = process.env.READLATER_ALLOW_SIGNUP !== '0';
const SESSION_TTL = 30 * 24 * 60 * 60 * 1000; // 30 days
// Email-to-save (optional): an inbound-email provider (e.g. Postmark) POSTs
// parsed messages to /api/inbound-email?secret=<READLATER_INBOUND_SECRET>.
// READLATER_INBOUND_DOMAIN (e.g. in.example.com) is what Settings displays
// after each account's private alias.
const INBOUND_SECRET = process.env.READLATER_INBOUND_SECRET || '';
const INBOUND_DOMAIN = process.env.READLATER_INBOUND_DOMAIN || '';

fs.mkdirSync(DATA_DIR, { recursive: true });

// Legacy single-token installs: this token is adopted by the first account.
let LEGACY_TOKEN = process.env.READLATER_TOKEN || '';
if (!LEGACY_TOKEN && fs.existsSync(TOKEN_FILE)) {
  LEGACY_TOKEN = fs.readFileSync(TOKEN_FILE, 'utf8').trim();
}

// ---------------------------------------------------------------- storage
const store = open(DATA_DIR);

// ---------------------------------------------------------------- server TTS
// Kokoro-synthesized article audio, pre-computed on save and cached on the
// volume. A tiny single-flight queue keeps synthesis serialized (one API call
// stream at a time) so a burst of saves doesn't hammer the provider.
const AUDIO_DIR = path.join(DATA_DIR, 'audio');
fs.mkdirSync(AUDIO_DIR, { recursive: true });
ttsStream.init(AUDIO_DIR);
const audioFile = (id, ext) => path.join(AUDIO_DIR, `${id}.${ext}`);
const audioMetaFile = (id) => path.join(AUDIO_DIR, `${id}.json`);
const readAudioMeta = (id) => {
  try { return JSON.parse(fs.readFileSync(audioMetaFile(id), 'utf8')); } catch { return null; }
};
// the audio file that actually backs an article's metadata ('' if missing)
const audioDataFile = (id) => {
  const meta = readAudioMeta(id);
  if (!meta) return '';
  const f = audioFile(id, meta.format || 'wav');
  return fs.existsSync(f) ? f : '';
};

const ttsQueued = new Set();
const ttsPending = [];
const ttsFailedAt = new Map(); // articleId -> ms of last failure (backoff)
const TTS_FAIL_COOLDOWN = 5 * 60 * 1000;
let ttsRunning = false;
const ttsProgress = new Map(); // articleId -> { done, total } paragraphs, while synthesizing
// A '<id>.synth' marker sits beside the audio while it is being made. One still
// there at startup means the last process died mid-synthesis (e.g. killed for
// memory): count that as a failure, so the phone's next poll falls back to the
// device voice instead of starting the same doomed job again. Scratch files
// from that run go too.
const ttsWorkBase = (id) => path.join(AUDIO_DIR, `${id}.tmp`);
const ttsMarker = (id) => path.join(AUDIO_DIR, `${id}.synth`);
for (const f of fs.readdirSync(AUDIO_DIR)) {
  if (f.endsWith('.synth')) {
    const id = f.slice(0, -'.synth'.length);
    console.error(`TTS for ${id} was cut off by a restart — not retrying for now`);
    ttsFailedAt.set(id, Date.now());
  }
  if (f.endsWith('.synth') || /\.tmp\.(pcm|opus|wav)$/.test(f)) {
    try { fs.unlinkSync(path.join(AUDIO_DIR, f)); } catch {}
  }
}

// ------------------------------------------------------- audio transcription
// Uploaded podcast audio → transcript article. Same single-flight queue shape
// as TTS: the upload responds immediately with a "Transcribing…" stub, one
// transcription runs at a time, and the article is filled in in place. The
// audio itself is spooled to disk while queued (an episode is tens of MB; the
// 512 MB machine should not hold several in memory) and deleted after.
// Related-highlights answers, keyed user:article. Each is several FTS queries on
// a single-threaded server, and the panel is often reopened while reading.
const relatedCache = new Map();
const RELATED_TTL_MS = 2 * 60 * 1000;

const sttQueued = new Set();
const sttPending = [];
let sttRunning = false;
const sttSpoolFile = (articleId) => path.join(DATA_DIR, `stt-upload-${articleId}`);
// Where audio lands while it arrives, before it has an article; renamed to its
// sttSpoolFile after. Same prefix, so a crash's leftovers are swept below too.
const incomingFile = () => path.join(DATA_DIR, `stt-upload-in-${newId()}`);
// Leftover spools from a crash mid-transcription: their jobs died with the
// process, so the files are just disk usage now.
for (const f of fs.readdirSync(DATA_DIR)) {
  if (f.startsWith('stt-upload-')) { try { fs.unlinkSync(path.join(DATA_DIR, f)); } catch {} }
}

/**
 * An episode from a subscribed feed: saved exactly like one shared out of a
 * player (same content-hash url, same transcription queue), plus the enclosure
 * url so the app can download the audio and play it.
 *
 * [audio] is the download ({file, size, hash}); the file is moved or removed.
 * Returns the article, or null when this audio is already here.
 */
async function saveFeedEpisode({ feed, item, audio, picked = false }) {
  const artUrl = 'audio:' + audio.hash.slice(0, 24);
  let a = store.articleByUrl(feed.userId, artUrl);
  if (a) {
    // The same audio under a second guid, or a feed re-publishing an item.
    store.setArticleAudioUrl(a.id, item.url, item.durationS);
    store.markFeedItemSeen(feed.id, item.guid, a.id);
    try { fs.unlinkSync(audio.file); } catch {}
    return null;
  }
  const id = newId();
  fs.renameSync(audio.file, sttSpoolFile(id));
  // The feed names the episode and the show; embedded tags are the fallback,
  // not the other way round — a publisher's RSS is better curated than its ID3.
  const tags = transcribe.audioMeta('', await transcribe.probeTags(sttSpoolFile(id)));
  const now = Date.now();
  a = {
    id, userId: feed.userId, url: artUrl,
    // One you picked by hand (often an old one) is new to your list now; one
    // taken by itself keeps the feed's order.
    savedAt: !picked && item.publishedAt && item.publishedAt < now ? item.publishedAt : now,
    publishedAt: item.publishedAt || null,
    archived: false, favorite: false, readParagraph: 0,
    source: 'podcast-feed',
    title: item.title || tags.title || transcribe.PLACEHOLDER_TITLE,
    byline: tags.byline,
    siteName: feed.title || tags.siteName || 'Podcast',
    imageUrl: item.imageUrl || feed.imageUrl || null,
    excerpt: 'Transcribing…',
    html: '<p>Transcribing… A long episode can take a few minutes; the text appears here when it is done.</p>',
    textContent: '', updatedAt: now,
  };
  store.insertArticle(a);
  store.setArticleAudioUrl(id, item.url, item.durationS);
  store.markFeedItemSeen(feed.id, item.guid, id);
  keepEpisode(id, item.url, sttSpoolFile(id));
  console.log(`article saved [podcast-feed] "${a.title}" from ${a.siteName} (${audio.size} bytes, transcribing)`);
  enqueueTranscription(id, feed.userId, `${a.title}.mp3`);
  return a;
}

/** Fetch and parse a subscribed feed now, storing its episode list. Throws
 *  when it can't be read. */
async function readFeed(feed) {
  const parsed = feeds.parseFeed((await feeds.fetchFeed(feed.url)).xml);
  store.saveFeedCatalog(feed.id, parsed.items);
  return parsed;
}

/** Most feeds one import may add — a big OPML export is ~100 shows. */
const FEED_IMPORT_MAX = 200;

/**
 * Subscribe a user to a feed. Reads it first, refusing one with no episodes;
 * everything already in it is marked seen, so the subscription starts with
 * the next episode published. Returns {status, body} for the API to send.
 */
async function subscribeFeed(userId, rawUrl, { autoProcess = true } = {}) {
  const feedUrl = sanitizeString(rawUrl, 2000);
  if (!feedUrl || !/^https?:\/\//i.test(feedUrl)) {
    return { status: 400, body: { error: 'a http(s) feed url is required' } };
  }
  const already = store.feedByUrl(userId, feedUrl);
  if (already) return { status: 200, body: { ...already, userId: undefined, alreadySubscribed: true } };
  let parsed;
  try {
    const got = await feeds.fetchFeed(feedUrl);
    parsed = feeds.parseFeed(got.xml || '');
  } catch (e) {
    return { status: 400, body: { error: `could not read that feed: ${e.message}` } };
  }
  if (!parsed.items.length) {
    return { status: 400, body: { error: 'that feed has no episodes in it (no <enclosure> audio found)' } };
  }
  // Two imports racing on the same URL: the unique index catches the second.
  if (store.feedByUrl(userId, feedUrl)) {
    return { status: 200, body: { ...store.feedByUrl(userId, feedUrl), userId: undefined, alreadySubscribed: true } };
  }
  const feed = {
    id: newId(), userId, url: feedUrl,
    title: parsed.title || hostOf(feedUrl), addedAt: Date.now(), autoProcess,
  };
  store.insertFeed(feed);
  store.touchFeed(feed.id, { imageUrl: parsed.imageUrl });
  // Everything in it right now counts as already seen: a subscription
  // starts with the next episode published, not the back catalogue.
  store.markFeedItemsSeen(feed.id, parsed.items.map((i) => i.guid));
  store.saveFeedCatalog(feed.id, parsed.items);
  console.log(`feed added "${feed.title}" (${feedUrl}) — ${parsed.items.length} existing episode(s) marked seen${autoProcess ? '' : ', new ones will wait'}`);
  return { status: 201, body: { ...feed, userId: undefined, existingEpisodes: parsed.items.length } };
}

/** Stream a file, honouring a single Range request (for seeking). */
function sendFileRange(req, res, file, mime) {
  const size = fs.statSync(file).size;
  const range = req.headers.range;
  if (range) {
    const m = /bytes=(\d+)-(\d*)/.exec(range);
    const start = m ? parseInt(m[1], 10) : 0;
    const end = m && m[2] ? parseInt(m[2], 10) : size - 1;
    res.writeHead(206, {
      'Content-Type': mime,
      'Content-Range': `bytes ${start}-${end}/${size}`,
      'Accept-Ranges': 'bytes',
      'Content-Length': end - start + 1,
    });
    return fs.createReadStream(file, { start, end }).pipe(res);
  }
  res.writeHead(200, { 'Content-Type': mime, 'Content-Length': size, 'Accept-Ranges': 'bytes' });
  return fs.createReadStream(file).pipe(res);
}

// ------------------------------------------------------- kept feed episodes
// The exact audio a feed episode was transcribed from, kept so the phone plays
// THIS copy. Hosts stitch different ads into every download, so a copy the
// phone fetched for itself had its ad breaks in other places and other
// lengths: the transcript's times (and the ad skips) drifted further off at
// each break. A copy named by the article's `audio:` hash is the same bytes.
//
// Episodes are tens of MB on a shared volume, so they are held only while
// wanted: until the article is archived or deleted, for EPISODE_KEEP_MS at
// most, within EPISODE_DIR_MAX_BYTES (oldest dropped first), and not at all
// when the disk is getting full. A phone that finds none falls back to the
// host's copy.
const EPISODE_DIR = path.join(DATA_DIR, 'episodes');
fs.mkdirSync(EPISODE_DIR, { recursive: true });
const EPISODE_KEEP_MS = 30 * 24 * 60 * 60 * 1000;
const EPISODE_DIR_MAX_BYTES = 1024 * 1024 * 1024;
const EPISODE_MIN_FREE_BYTES = 1024 * 1024 * 1024;
// Cover art pulled out of shared audio files, named by a hash of the image so
// re-shares and episodes of one show share a file. Small (≤600px JPEG) and
// public: a list thumbnail has to load without the app's token, and a hash
// name gives nothing away about the library.
const ART_DIR = path.join(DATA_DIR, 'art');
fs.mkdirSync(ART_DIR, { recursive: true });
const ART_NAME = /^[0-9a-f]{24}\.jpg$/;

/** List artwork for a shared episode: its embedded cover, else the artwork of
 *  the subscribed show it names, else null. */
async function sharedEpisodeArt(req, file, userId, showName) {
  const jpg = await transcribe.extractCover(file);
  if (jpg) {
    const name = crypto.createHash('sha256').update(jpg).digest('hex').slice(0, 24) + '.jpg';
    const dest = path.join(ART_DIR, name);
    try {
      if (!fs.existsSync(dest)) fs.writeFileSync(dest, jpg);
      return `${originOf(req)}/api/art/${name}`;
    } catch (e) { console.warn(`cover art not saved: ${e.message}`); }
  }
  return store.feedArtByTitle(userId, showName) || null;
}

const EPISODE_TYPES = { mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', ogg: 'audio/ogg', opus: 'audio/ogg', wav: 'audio/wav' };

const episodeFiles = () => fs.readdirSync(EPISODE_DIR)
  .filter((f) => /^[\w-]+\.\w+$/.test(f))
  .map((f) => {
    const st = fs.statSync(path.join(EPISODE_DIR, f));
    return { name: f, id: f.slice(0, f.lastIndexOf('.')), size: st.size, mtime: st.mtimeMs };
  });
const episodeFile = (id) => {
  const f = episodeFiles().find((e) => e.id === id);
  return f ? path.join(EPISODE_DIR, f.name) : '';
};

/** Keep the audio in [file] for the phone: a second name for the same bytes
 *  (both are on the data volume), so nothing is copied, and it outlives the
 *  transcriber removing its own. */
function keepEpisode(id, enclosureUrl, file) {
  try {
    sweepEpisodes();
    let free = Infinity;
    try { const s = fs.statfsSync(EPISODE_DIR); free = s.bavail * s.bsize; } catch {}
    if (free < EPISODE_MIN_FREE_BYTES) { // the file is already counted: it is on this disk
      console.log(`episode ${id} not kept: ${Math.round(free / 1024 / 1024)}MB free`);
      return;
    }
    let ext = 'mp3';
    try { ext = (new URL(enclosureUrl).pathname.match(/\.(\w{2,4})$/) || [])[1]?.toLowerCase() || 'mp3'; } catch {}
    if (!EPISODE_TYPES[ext]) ext = 'mp3';
    fs.linkSync(file, path.join(EPISODE_DIR, `${id}.${ext}`));
    sweepEpisodes(); // may drop the oldest to stay under the cap
  } catch (e) {
    console.error(`episode ${id} not kept: ${e.message}`);
  }
}

/** Done with an episode here (archived or deleted): its audio goes now
 *  rather than at the next sweep. */
function dropEpisode(id) {
  const f = episodeFile(id);
  if (f) { try { fs.unlinkSync(f); } catch {} }
}

/** Drop episodes nobody will play: archived, deleted, too old, or past the cap. */
function sweepEpisodes() {
  let files;
  try { files = episodeFiles(); } catch { return; }
  const now = Date.now();
  const kept = [];
  for (const f of files) {
    const st = store.articleState(f.id);
    if (!st || st.archived || now - f.mtime > EPISODE_KEEP_MS) {
      try { fs.unlinkSync(path.join(EPISODE_DIR, f.name)); } catch {}
    } else kept.push(f);
  }
  kept.sort((a, b) => b.mtime - a.mtime); // newest first
  let total = 0;
  for (const f of kept) {
    total += f.size;
    if (total > EPISODE_DIR_MAX_BYTES) { try { fs.unlinkSync(path.join(EPISODE_DIR, f.name)); } catch {} }
  }
}

/** ", 2 ads (1:30 Squarespace; 22:10 BetterHelp)" for the log, or "". */
function describeAds(ads) {
  if (!ads || !ads.length) return '';
  const at = (s) => `${Math.floor(s / 60)}:${String(Math.floor(s % 60)).padStart(2, '0')}`;
  return `, ${ads.length} ad${ads.length === 1 ? '' : 's'} (`
    + ads.map((a) => `${at(a.startS)}–${at(a.endS)} ${a.what}`.trim()).join('; ') + ')';
}

/** Queue a transcription whose audio the caller has already spooled to
 *  sttSpoolFile(articleId). */
function enqueueTranscription(articleId, userId, filename) {
  if (sttQueued.has(articleId)) return;
  sttQueued.add(articleId);
  sttPending.push({ articleId, userId, filename });
  pumpStt();
}

async function pumpStt() {
  if (sttRunning) return;
  sttRunning = true;
  while (sttPending.length) {
    const job = sttPending.shift();
    const spool = sttSpoolFile(job.articleId);
    try {
      const a = store.getArticle(job.articleId, job.userId);
      if (a) {
        const r = await transcribe.transcribeToArticle(spool, job.filename);
        // No filename or tag named the episode: let the transcript name it.
        const title = a.title === transcribe.PLACEHOLDER_TITLE
          ? (await require('./llm').titleForTranscript(r.textContent)) || a.title
          : a.title;
        store.updateArticleContent(a.id, withSkipRules(job.userId, {
          title,
          byline: a.byline,
          siteName: a.siteName,
          excerpt: sanitizeString(transcribe.transcriptExcerpt(r.html)
            || r.textContent.replace(/\s+/g, ' ').trim(), 300),
          html: r.html,
          textContent: r.textContent.slice(0, 500000),
          updatedAt: Date.now(),
        }));
        console.log(`article transcribed [audio] ${job.filename}: ${r.textContent.length} chars`
          + (r.durationS ? ` from ${Math.round(r.durationS / 60)} min` : '') + describeAds(r.ads));
      }
    } catch (e) {
      console.error(`transcription failed for ${job.articleId}: ${e.message}`);
      const a = store.getArticle(job.articleId, job.userId);
      // Put the failure where the user will look for the transcript — but
      // never overwrite a transcript that already exists.
      if (a && !(a.textContent || '').trim()) {
        const msg = String(e.message || 'unknown error').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        store.updateArticleContent(a.id, {
          title: a.title, byline: a.byline, siteName: a.siteName,
          excerpt: 'Transcription failed',
          html: `<p>Transcription failed: ${msg}</p><p>Upload the file again to retry.</p>`,
          textContent: '', updatedAt: Date.now(),
        });
      }
    } finally {
      sttQueued.delete(job.articleId);
      try { fs.unlinkSync(spool); } catch {}
    }
  }
  sttRunning = false;
}

// Whether to pre-generate the Kokoro (server) voice automatically when an
// article is saved/updated. Pre-generating on every save is the biggest
// recurring cost of the server voice, so it's OFF by default for now — the
// on-device voice is the daily driver. Set TTS_GENERATE_ON_SAVE=1 to bring back
// save-time pre-generation. On-demand generation is unaffected: opening an
// article with the server voice selected, or POST /articles/:id/audio, still
// synthesizes on request.
const TTS_GENERATE_ON_SAVE = process.env.TTS_GENERATE_ON_SAVE === '1';

function enqueueTts(articleId, userId, force = false) {
  if (!tts.enabled()) return false;
  if (ttsQueued.has(articleId)) return true;
  if (!force && fs.existsSync(audioMetaFile(articleId))) return false;
  // Don't re-attempt a recently-failed synth on every status poll (e.g. while
  // the provider is out of balance) — a manual POST (force) clears this.
  if (!force) {
    const failedAt = ttsFailedAt.get(articleId);
    if (failedAt && Date.now() - failedAt < TTS_FAIL_COOLDOWN) return false;
  }
  ttsQueued.add(articleId);
  ttsPending.push({ articleId, userId });
  pumpTts();
  return true;
}

// Save-time pre-generation, gated by TTS_GENERATE_ON_SAVE. Every "generate audio
// because an article was just saved or updated" path goes through here, so the
// switch has one obvious home and on-demand generation stays untouched.
function enqueueTtsOnSave(articleId, userId, force = false) {
  if (!TTS_GENERATE_ON_SAVE) return false;
  return enqueueTts(articleId, userId, force);
}

async function pumpTts() {
  if (ttsRunning) return;
  ttsRunning = true;
  while (ttsPending.length) {
    const { articleId, userId } = ttsPending.shift();
    try {
      const a = store.getArticle(articleId, userId);
      if (a) {
        const t0 = Date.now();
        fs.writeFileSync(ttsMarker(articleId), String(t0));
        const r = await tts.synthesizeArticle(a, ttsWorkBase(articleId), (done, total) => {
          ttsProgress.set(articleId, { done, total });
        });
        // remove any prior file of the other format so only one is kept
        for (const ext of ['wav', 'opus']) {
          if (ext !== r.format) { try { fs.unlinkSync(audioFile(articleId, ext)); } catch {} }
        }
        fs.renameSync(r.file, audioFile(articleId, r.format));
        fs.writeFileSync(audioMetaFile(articleId), JSON.stringify({
          format: r.format, mime: r.mime, voice: r.voice, durationMs: r.durationMs,
          sampleRate: r.sampleRate, paragraphOffsetsMs: r.paragraphOffsetsMs,
          size: r.size, createdAt: Date.now(),
        }));
        console.log(`TTS synthesized ${articleId}: ${r.size} bytes ${r.format}, ${r.paragraphOffsetsMs.length} paragraphs, `
          + `${Math.round(r.durationMs / 60000)} min of audio in ${Math.round((Date.now() - t0) / 1000)}s`);
        ttsFailedAt.delete(articleId);
      }
    } catch (e) {
      console.error(`TTS failed for ${articleId}: ${e.message}`);
      ttsFailedAt.set(articleId, Date.now());
    } finally {
      try { fs.unlinkSync(ttsMarker(articleId)); } catch {}
      ttsProgress.delete(articleId);
      ttsQueued.delete(articleId);
    }
  }
  ttsRunning = false;
}

/** Pull an original publish date (ms) from the page's metadata, if present. */
function pagePublishedAt(pageHtml) {
  const m = pageHtml.match(/<meta[^>]+(?:property|name|itemprop)=["'](?:article:published_time|datePublished|publishdate|date|dc\.date(?:\.issued)?)["'][^>]+content=["']([^"']+)["']/i)
    || pageHtml.match(/<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name|itemprop)=["'](?:article:published_time|datePublished)["']/i)
    || pageHtml.match(/<time[^>]+datetime=["']([^"']+)["']/i);
  if (!m) return null;
  const t = Date.parse(m[1].trim());
  return Number.isFinite(t) && t > 0 && t < Date.now() + 86400000 ? t : null;
}

/** Pull an og:image / twitter:image from page HTML, resolved to an absolute URL. */
function ogImage(pageHtml, baseUrl) {
  const m = pageHtml.match(/<meta[^>]+(?:property|name)=["'](?:og:image(?::url)?|twitter:image)["'][^>]+content=["']([^"']+)["']/i)
    || pageHtml.match(/<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["'](?:og:image(?::url)?|twitter:image)["']/i);
  if (!m) return null;
  try { return new URL(m[1].trim(), baseUrl).href.slice(0, 2000); } catch { return null; }
}

/**
 * File a passage from a printed book (photographed on the phone) under a book:
 * the Kindle or photo book [b.articleId], or the book titled [b.title] (reused
 * if one has that title, else made). Appended Kindle-style — sections split by
 * <hr>, one <p> per passage — with a highlight row on it. Returns
 * {status, body}; retrying the same passage returns the existing highlight.
 */
function filePhotoHighlight(userId, b) {
  const text = sanitizeString(b.text, 20000);
  if (!text || !text.trim()) return { status: 400, body: { error: 'text is required' } };
  const note = sanitizeString(b.note, 20000) || null;
  const page = sanitizeString(b.page, 40) || null;
  let a = null;
  if (b.articleId) {
    a = store.getArticle(String(b.articleId), userId);
    if (!a || !['kindle', 'photo'].includes(a.source)) return { status: 404, body: { error: 'book not found' } };
  } else {
    const title = sanitizeString(b.title, 300);
    if (!title || !title.trim()) return { status: 400, body: { error: 'articleId or title is required' } };
    const byline = sanitizeString(b.byline, 200) || null;
    // The same book typed twice, or a Kindle book named by hand: reuse it.
    const want = title.trim().toLowerCase();
    const match = store.highlightBooks(userId).find((k) => String(k.title).trim().toLowerCase() === want);
    if (match) a = store.getArticle(match.id, userId);
    if (!a) {
      const now = Date.now();
      a = {
        id: newId(), userId: userId,
        url: 'book:' + crypto.createHash('sha256').update(`${want}|${(byline || '').toLowerCase()}`).digest('hex').slice(0, 24),
        // Archived like Kindle books: a record of something read, not a
        // queue item. The highlights pages ignore archived state.
        savedAt: now, archived: true, favorite: false, readParagraph: 0,
        source: 'photo',
        title: title.trim(), byline, siteName: 'Book', excerpt: '', html: '', textContent: '', updatedAt: now,
      };
      store.insertArticle(a);
      a = store.getArticle(a.id, userId);
    }
  }
  const clientId = 'photo-' + crypto.createHash('sha256').update(`${a.id}|${text}`).digest('hex').slice(0, 24);
  const dup = store.highlightByClientId(userId, clientId);
  if (dup) return { status: 200, body: { article: pubArticle(a), highlight: dup } };
  // Kindle-style body: sections split by <hr>, one <p> per passage, and a
  // highlight's paragraphIndex counts <p>s only (headings don't count).
  const oldHtml = String(a.html || '');
  const paragraphIndex = (oldHtml.match(/<p[\s>]/g) || []).length;
  const section = (page ? `<h2>Page ${escapeText(page)}</h2>\n` : '') + `<p>${escapeText(text)}</p>`;
  const now = Date.now();
  store.updateArticleContent(a.id, {
    title: a.title, byline: a.byline, siteName: a.siteName,
    excerpt: a.excerpt || sanitizeString(text.replace(/\s+/g, ' ').trim(), 300),
    html: oldHtml.trim() ? `${oldHtml}\n<hr>\n${section}` : section,
    textContent: `${a.textContent || ''} ${text}`.trim().slice(0, 500000),
    updatedAt: now,
  });
  const h = {
    id: newId(), userId: userId, clientId, articleId: a.id,
    text, note, paragraphIndex, location: page, createdAt: now,
  };
  store.insertHighlight(h);
  console.log(`highlight saved [photo] into "${a.title}"`);
  return { status: 201, body: { article: pubArticle(store.getArticle(a.id, userId)), highlight: h } };
}

/**
 * A PDF re-imported over its earlier article may be paragraphed differently
 * (the splitter now honours first-line indents). Move the reading/listening
 * positions and highlight anchors from [old] to the same text in [newHtml].
 */
function keepPdfPlace(old, newHtml, now) {
  const parasOf = (html) => [...String(html || '').matchAll(/<p>([\s\S]*?)<\/p>/g)]
    .map((m) => m[1].replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&'));
  const before = parasOf(old.html);
  const after = parasOf(newHtml);
  if (!before.length || !after.length) return;
  if (before.length === after.length && before.every((p, i) => p === after[i])) return;
  const r = pdf.reanchor(before, after);
  store.patchArticle(old.id, {
    readParagraph: r.para(old.readParagraph || 0),
    ttsParagraph: r.para(old.ttsParagraph || 0),
    updatedAt: now,
  });
  for (const h of store.highlightsForArticle(old.id)) {
    const p = r.text(h.text, h.paragraphIndex);
    if (Number.isInteger(p) && p !== h.paragraphIndex) store.setHighlightParagraph(h.id, p);
  }
}

/**
 * Drop the user's boilerplate phrases from article content on its way to the
 * database. Every write of html/textContent goes through this, so a rule
 * applies no matter which path produced the article — extension, save-by-URL,
 * LLM rescue, PDF import or email.
 *
 * Save-time only: paragraph indices anchor highlights and reading positions,
 * so filtering an article that already has them would re-anchor them silently.
 */
function withSkipRules(userId, fields, url) {
  // Built-in per-publisher rules run first (they truncate), then the user's
  // phrase rules run over what's left.
  let input = fields;
  // Back-to-back duplicate blocks (a caption per responsive image, …), any site.
  const { repeats, ...deduped } = skip.applyRepeatedBlocks(input);
  if (repeats) {
    console.log(`removed ${repeats} repeated block(s)${url ? ` from ${url}` : ''}`);
    input = deduped;
  }
  if (url) {
    const { truncated, cartoons, ...cut } = skip.applyDomainRules(url, input);
    if (truncated) console.log(`domain rule: truncated ${url} at its end-of-article mark`);
    if (cartoons) console.log(`domain rule: removed ${cartoons} cartoon insert(s) from ${url}`);
    if (truncated || cartoons) input = cut;
  }
  const rules = store.listSkipRules(userId);
  if (!rules.length) return input;
  const { removed, ...clean } = skip.applySkipRules(rules, input);
  if (!removed.length) return input;

  const perRule = new Map();
  for (const r of removed) perRule.set(r.ruleId, (perRule.get(r.ruleId) || 0) + 1);
  for (const [id, n] of perRule) store.bumpSkipRuleHits(id, n);
  console.log(`skip rules removed ${removed.length} block(s): ` +
    removed.map((r) => JSON.stringify(r.text.slice(0, 60))).join(', '));
  return clean;
}

// Adopt the URL a fetch actually resolved to. Newsletter tracking links
// (Mailchimp list-manage, Substack, …) redirect to the publisher's real
// article; keeping the resolved link means reparse / "view original" go
// straight to the publisher instead of re-triggering the rate-limited tracker,
// and the title/site name reflect the publisher rather than the mailer. Guarded
// by the (userId, url) unique index — if the resolved URL is already saved, keep
// the original so we don't collide. Returns the URL callers should go on using.
function canonicalizeArticleUrl(articleId, userId, artUrl, finalUrl) {
  if (finalUrl && finalUrl !== artUrl && /^https?:\/\//i.test(finalUrl)
      && !store.articleByUrl(userId, finalUrl)) {
    try { store.setArticleUrl(articleId, finalUrl); return finalUrl; } catch { /* keep original */ }
  }
  return artUrl;
}

/**
 * Fill an article from a YouTube video's transcript (youtube.js). Returns
 * false, changing nothing, when the URL isn't a video, YouTube won't say, or
 * the article has highlights (they are anchored to paragraph numbers, which a
 * new body would shift). Callers fall back to whatever they did before.
 */
async function fillYouTube(articleId, userId, artUrl) {
  const ytId = youtube.videoIdOf(artUrl);
  if (!ytId) return false;
  let video;
  try {
    video = await youtube.fetchVideoArticle(ytId);
  } catch (e) {
    console.log(`youtube: no transcript for ${artUrl} (${e.message})`);
    return false;
  }
  if (!store.getArticle(articleId, userId) || store.highlightCountForArticle(articleId) > 0) return false;
  const { transcript, ...fields } = video;
  store.updateArticleContent(articleId, withSkipRules(userId, { ...fields, updatedAt: Date.now() }, artUrl));
  enqueueTtsOnSave(articleId, userId, true);
  console.log(`youtube: ${artUrl} saved as its ${transcript ? 'transcript' : 'description'} (${fields.textContent.length} chars)`);
  return true;
}

/**
 * Retry flagged saves the server can now do better on by itself. Today that
 * is YouTube videos, saved as the watch page's footer before transcripts were
 * fetched. Runs shortly after boot and then every few hours; a video YouTube
 * still refuses stays flagged and is simply tried again next time.
 */
async function repairProblems() {
  let fixed = 0;
  for (const u of store.allUsers()) {
    for (const p of store.listProblems(u.id)) {
      if (youtube.videoIdOf(p.url) && await fillYouTube(p.id, u.id, p.url)) fixed++;
    }
  }
  if (fixed) console.log(`problems: repaired ${fixed} flagged article(s)`);
  return fixed;
}
const REPAIR_INTERVAL_MS = 6 * 60 * 60 * 1000;

// Background page fetch + extraction for save-by-URL, so the client isn't kept
// waiting on a slow page. Updates the placeholder article in place.
async function fillSavedUrl(articleId, userId, artUrl) {
  const setContent = (fields) => {
    const cur = store.getArticle(articleId, userId);
    if (cur) {
      store.updateArticleContent(articleId, withSkipRules(userId,
        { byline: null, siteName: hostOf(artUrl), updatedAt: Date.now(), ...fields }, artUrl));
    }
    return cur;
  };
  // A video: its transcript, not its watch page (see youtube.js).
  if (await fillYouTube(articleId, userId, artUrl)) return;
  let pageHtml = '';
  try {
    const r = await fetchPage(artUrl);
    // Adopt the resolved URL even on failure: if the tracker redirected and the
    // publisher then errored, we still want to store the publisher's link so a
    // later reparse retries it directly instead of the rate-limited tracker.
    artUrl = canonicalizeArticleUrl(articleId, userId, artUrl, r.finalUrl);
    if (!r.ok) { setContent({ title: hostOf(artUrl) || artUrl, excerpt: `Fetch failed (${r.status})`, html: `<p>Couldn't fetch this page (HTTP ${r.status}). Original: ${escapeText(artUrl)}</p>`, textContent: '' }); return; }
    pageHtml = r.html;
  } catch (e) {
    setContent({ title: hostOf(artUrl) || artUrl, excerpt: 'Could not fetch the page', html: `<p>Couldn't fetch this page. Original: ${escapeText(artUrl)}</p>`, textContent: '' });
    return;
  }

  const titleMatch = pageHtml.match(/<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']/i)
    || pageHtml.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
  // Decoded: titles are shown escaped, so a raw "&amp;" came out as "&amp;amp;".
  const metaTitle = titleMatch ? sanitizeString(youtube.decode(titleMatch[1]).replace(/\s+/g, ' ').trim(), 500) : (hostOf(artUrl) || artUrl);
  const imageUrl = ogImage(pageHtml, artUrl);
  const publishedAt = pagePublishedAt(pageHtml);

  // Readability first (strips nav/ads/newsletter cruft); fall back to a crude
  // full-text dump only when it can't find a real article.
  const readable = extractReadable(pageHtml, artUrl);
  let title, fields;
  if (readable && readable.textContent.length >= 250) {
    title = readable.title || metaTitle;
    fields = {
      title, byline: readable.byline, siteName: readable.siteName || hostOf(artUrl),
      imageUrl, publishedAt, excerpt: readable.excerpt,
      html: readable.html, textContent: readable.textContent,
    };
  } else {
    title = metaTitle;
    const bodyText = pageHtml
      .replace(/<(script|style|head|noscript|svg|template)\b[\s\S]*?<\/\1\s*>/gi, ' ')
      .replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim();
    fields = {
      title, imageUrl, publishedAt, excerpt: sanitizeString(bodyText, 300),
      html: `<p>${escapeText(bodyText.slice(0, 200000))}</p>`, textContent: bodyText.slice(0, 200000),
    };
  }
  if (!setContent(fields)) return;
  enqueueTtsOnSave(articleId, userId);

  // LLM rescue only when extraction was weak (Readability failed or thin) — no
  // point paying for it when Readability already produced a clean article.
  const weak = !readable || readable.textContent.length < 600;
  if (weak && llm.enabled()) {
    llm.extractArticle({ url: artUrl, title, pageHtml })
      .then((better) => {
        if (!better || !better.textContent || better.textContent.length < 400) return;
        const cur = store.getArticle(articleId, userId);
        if (!cur || better.textContent.length <= (cur.textContent || '').length) return;
        store.updateArticleContent(articleId, withSkipRules(userId, {
          title: cur.title, byline: cur.byline, siteName: cur.siteName,
          excerpt: better.textContent.slice(0, 300),
          html: better.html, textContent: better.textContent, updatedAt: Date.now(),
        }, artUrl));
        enqueueTtsOnSave(articleId, userId, true);
        console.log(`save-url LLM-upgraded ${articleId} (${(cur.textContent || '').length} → ${better.textContent.length})`);
      })
      .catch((e) => console.error(`save-url LLM upgrade failed for ${articleId}: ${e.message}`));
  }
}

store.pruneSessions(Date.now());
// An orderly stop (a deploy) isn't the crash the .synth marker is there to
// catch: drop the marker so the next process just starts that audio again.
const clearTtsMarkers = () => { for (const id of ttsQueued) { try { fs.unlinkSync(ttsMarker(id)); } catch {} } };
process.on('SIGINT', () => { clearTtsMarkers(); store.close(); process.exit(0); });
process.on('SIGTERM', () => { clearTtsMarkers(); store.close(); process.exit(0); });

const newId = () => crypto.randomBytes(8).toString('hex');

const newEmailAlias = (username) =>
  `${String(username).toLowerCase()}-${crypto.randomBytes(3).toString('hex')}`;

// ---------------------------------------------------------------- accounts
function hashPassword(password) {
  const salt = crypto.randomBytes(16).toString('hex');
  const hash = crypto.scryptSync(password, salt, 64).toString('hex');
  return `${salt}:${hash}`;
}

function verifyPassword(stored, password) {
  const [salt, hash] = String(stored || '').split(':');
  if (!salt || !hash) return false;
  const candidate = crypto.scryptSync(password, salt, 64);
  const expected = Buffer.from(hash, 'hex');
  return candidate.length === expected.length && crypto.timingSafeEqual(candidate, expected);
}

const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest();

function findUserByToken(token) {
  if (!token) return null;
  const presented = sha256(token);
  let found = null;
  for (const u of store.allUsers()) {
    if (crypto.timingSafeEqual(presented, sha256(u.token))) found = u;
  }
  return found;
}

const findUserByName = (username) => store.userByName(username);

/** Returns {user} or {error}. The first account adopts the legacy token and any pre-account data. */
function createUser(username, password) {
  if (!/^[a-zA-Z0-9_-]{3,32}$/.test(String(username || ''))) {
    return { error: 'username must be 3-32 characters: letters, digits, - or _' };
  }
  if (typeof password !== 'string' || password.length < 8) {
    return { error: 'password must be at least 8 characters' };
  }
  if (store.userByName(username)) return { error: 'that username is taken' };
  const first = store.userCount() === 0;
  const user = {
    id: newId(),
    username: String(username),
    passwordHash: hashPassword(password),
    token: (first && LEGACY_TOKEN) || crypto.randomBytes(24).toString('hex'),
    emailAlias: newEmailAlias(username),
    createdAt: Date.now(),
  };
  store.insertUser(user);
  if (first) store.adoptOrphans(user.id);
  return { user };
}

// ---------------------------------------------------------------- sessions
const isHttps = (req) => (req.headers['x-forwarded-proto'] || '').split(',')[0].trim() === 'https';

/**
 * The origin a browser reached us on, for building links we hand back to the
 * user (share links, the email-in address). Behind fly.io the TLS terminates
 * at the proxy, so the scheme has to come from x-forwarded-proto, not the
 * socket — otherwise every share link would come out as http://.
 */
const originOf = (req) =>
  `${(req.headers['x-forwarded-proto'] || '').split(',')[0].trim() || 'http'}://${req.headers.host || 'localhost'}`;

function parseCookies(req) {
  const out = {};
  for (const part of String(req.headers.cookie || '').split(';')) {
    const i = part.indexOf('=');
    if (i > 0) out[part.slice(0, i).trim()] = decodeURIComponent(part.slice(i + 1).trim());
  }
  return out;
}

function createSession(userId) {
  const sid = crypto.randomBytes(32).toString('base64url');
  store.putSession(sid, userId, Date.now() + SESSION_TTL);
  return sid;
}

function sessionCookie(sid, req, { clear = false } = {}) {
  const attrs = [
    `rl_sid=${clear ? '' : sid}`,
    'Path=/',
    'HttpOnly',
    'SameSite=Lax',
    `Max-Age=${clear ? 0 : Math.floor(SESSION_TTL / 1000)}`,
  ];
  if (isHttps(req)) attrs.push('Secure');
  return attrs.join('; ');
}

function getSessionUser(req) {
  const sid = parseCookies(req).rl_sid;
  if (!sid) return null;
  const s = store.getSession(sid);
  if (!s) return null;
  if (s.expiresAt < Date.now()) { store.deleteSession(sid); return null; }
  return store.userById(s.userId);
}

function destroySession(req) {
  const sid = parseCookies(req).rl_sid;
  if (sid) store.deleteSession(sid);
}

// ---------------------------------------------------------------- helpers
function pubArticleMeta(a) {
  const { html, textContent, userId, domain, ...meta } = a;
  return meta;
}
function pubArticle(a) {
  const { userId, domain, ...pub } = a;
  return pub;
}
function pubHighlight(h) {
  const { userId, ...pub } = h;
  return pub;
}

// A highlight always hangs off an article, but "save this quote" from the
// extension is explicitly *not* a request to save the page. Pages that aren't
// in the library get a stub article to hang it off: archived on arrival (the
// point was the quote, not another thing to read) and with no body of its own
// beyond the quotes, rebuilt from them each time one is added — so the reader
// and full-text search still show something. `source` marks the stub, so a
// later real save of the same URL can take the article over.
const HIGHLIGHT_STUB = 'browser-highlight';

function rebuildStubBody(article) {
  const hs = store.highlightsForArticle(article.id);
  const para = (s) => String(s).split(/\n+/).map((l) => l.trim()).filter(Boolean)
    .map((l) => `<p>${escapeText(l)}</p>`).join('');
  const html = hs.map((h) =>
    `<blockquote>${para(h.text)}</blockquote>${h.note ? para(h.note) : ''}`).join('\n');
  store.updateArticleContent(article.id, {
    title: article.title,
    byline: article.byline,
    siteName: article.siteName,
    excerpt: (hs.length ? hs[0].text : '').slice(0, 300),
    html,
    textContent: null, // derived from the html above
    updatedAt: Date.now(),
  });
}

const searchArticles = (user, opts) => store.searchArticles(user.id, opts);
const countArticles = (user, opts) => store.countArticles(user.id, opts);

function json(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
  });
  res.end(body);
}

function readBody(req) {
  return readBodyBuffer(req, MAX_BODY).then((b) => b.toString('utf8'));
}

function readBodyBuffer(req, limit) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => {
      size += c.length;
      if (size > limit) { reject(new Error('body too large')); req.destroy(); return; }
      chunks.push(c);
    });
    req.on('end', () => resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}

/** The first [n] bytes of a file — enough to tell audio from the rest. */
function readHead(file, n) {
  const fd = fs.openSync(file, 'r');
  try {
    const head = Buffer.alloc(n);
    return head.subarray(0, fs.readSync(fd, head, 0, n, 0));
  } finally {
    fs.closeSync(fd);
  }
}

/** Parses a JSON or application/x-www-form-urlencoded body into a plain object. */
function parseBody(raw, contentType) {
  if ((contentType || '').includes('application/x-www-form-urlencoded')) {
    return Object.fromEntries(new URLSearchParams(raw));
  }
  return JSON.parse(raw || '{}');
}

function sanitizeString(v, max = 2000) {
  if (typeof v !== 'string') return null;
  return v.slice(0, max);
}

const escapeText = (s) =>
  String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

/**
 * Best-effort cleanup of email HTML (extension-saved articles are cleaned in
 * the browser; email bodies arrive raw). Defense in depth only — clients
 * render stored HTML under a strict CSP (web) or via a text parser (Android).
 */
function sanitizeEmailHtml(html) {
  return String(html)
    .replace(/<(script|style|head|title)\b[\s\S]*?<\/\1\s*>/gi, '')
    .replace(/<(iframe|object|embed|form|link|meta|base)\b[^>]*>/gi, '')
    .replace(/<\/(iframe|object|embed|form)\s*>/gi, '')
    .replace(/\son\w+\s*=\s*("[^"]*"|'[^']*'|[^\s>]+)/gi, '')
    .replace(/(href|src)\s*=\s*(["']?)\s*javascript:[^"'\s>]*\2/gi, '$1="#"');
}

/**
 * Turn a parsed email into an article row. Shared by the inbound-email webhook
 * and the IMAP poller so both store identical rows and dedupe identically:
 * `email:<messageId>` is the article URL, so redelivery (webhook retries, or a
 * message the poller sees twice) is a no-op rather than a duplicate.
 */
function saveEmailArticle({ userId, messageId, subject, from, date, html, text }) {
  const url = `email:${messageId}`;
  const existing = store.articleByUrl(userId, url);
  if (existing) return { article: existing, created: false };

  const body = typeof text === 'string' ? text : '';
  // Restructure newsletter soup into real paragraphs (and drop duplicate
  // subheaders/captions). Falls back to the raw-sanitized body if that yields
  // nothing, and to the plain-text part if there's no HTML at all — so we never
  // store an empty article.
  let articleHtml;
  if (typeof html === 'string' && html.trim()) {
    articleHtml = emailToCleanHtml(html, { title: subject }) || sanitizeEmailHtml(html);
  } else {
    articleHtml = `<pre>${escapeText(body)}</pre>`;
  }
  const article = withSkipRules(userId, {
    id: newId(),
    userId,
    url,
    savedAt: Date.parse(date) || Date.now(),
    archived: false, favorite: false, readParagraph: 0,
    title: sanitizeString(subject) || '(no subject)',
    byline: sanitizeString(from),
    siteName: 'Email',
    excerpt: sanitizeString(body.replace(/\s+/g, ' ').trim(), 300),
    html: articleHtml,
    textContent: body ? body.slice(0, 200000) : null,
    // Keep the raw email HTML: it can't be re-fetched, so it's the only way to
    // reparse a mis-parsed newsletter or show its original.
    sourceHtml: typeof html === 'string' && html.trim() ? html.slice(0, SOURCE_CAP) : null,
    source: 'email',
    updatedAt: Date.now(),
  });
  store.insertArticle(article);
  console.log(`article saved [email] ${url}`);
  enqueueTtsOnSave(article.id, userId); // emailed newsletters get audio like any other save
  return { article, created: true };
}

/** res.write() that waits for 'drain', so a slow client throttles us instead
 *  of filling the socket buffer with the whole export. */
function write(res, chunk) {
  if (res.write(chunk)) return Promise.resolve();
  return new Promise((resolve, reject) => {
    const onDrain = () => { res.off('close', onClose); resolve(); };
    const onClose = () => { res.off('drain', onDrain); reject(new Error('client disconnected')); };
    res.once('drain', onDrain);
    res.once('close', onClose);
  });
}

/**
 * Stream one account's full backup as JSON. Hand-assembled rather than
 * JSON.stringify'd whole: articles carry inline HTML, and a real account is
 * bigger than the heap (a 20k-article account OOMs the process if buffered).
 *
 * `counts` is written in the header, before the rows, so a restore can verify
 * it received everything the server intended to send.
 */
const exportHead = (user) => ({
  format: 'earmark-export/1',
  exportedAt: Date.now(),
  username: user.username,
  counts: {
    articles: store.articleCount(user.id),
    highlights: store.highlightCount(user.id),
  },
  views: store.listViews(user.id).map(({ userId: _u, ...v }) => v),
});

async function streamExport(res, user) {
  const head = exportHead(user);
  // Open the object with the scalar fields, then splice in the big arrays.
  await write(res, JSON.stringify(head).slice(0, -1));

  for (const [key, rows] of [
    ['articles', store.iterExport.articles(user.id)],
    ['highlights', store.iterExport.highlights(user.id)],
  ]) {
    await write(res, `,${JSON.stringify(key)}:[`);
    let first = true;
    for (const row of rows) {
      await write(res, (first ? '' : ',') + JSON.stringify(row));
      first = false;
    }
    await write(res, ']');
  }
  await write(res, '}');
  res.end();
}

/**
 * Line-delimited export: a header line, one line per record, then an "end"
 * trailer carrying the row counts actually written.
 *
 * This is the format to back up with. A whole account serialized as one JSON
 * document cannot be read back — V8 refuses to build a string over ~536M
 * characters, and a real account exceeds that — whereas NDJSON streams in both
 * directions. The trailer is what makes truncation detectable: every line of a
 * half-downloaded file still parses, so without it a cut-off backup looks fine.
 */
async function streamExportNdjson(res, user) {
  const line = (o) => JSON.stringify(o) + '\n'; // stringify escapes newlines, so 1 record == 1 line
  await write(res, line(exportHead(user)));

  let articles = 0;
  for (const a of store.iterExport.articles(user.id)) {
    await write(res, line({ type: 'article', data: a }));
    articles++;
  }
  let highlights = 0;
  for (const h of store.iterExport.highlights(user.id)) {
    await write(res, line({ type: 'highlight', data: h }));
    highlights++;
  }
  await write(res, line({ type: 'end', articles, highlights }));
  res.end();
}

// ---------------------------------------------------------------- routing
const ctx = {
  store, newId, sanitizeString, readBody, parseBody,
  createUser, verifyPassword, findUserByName, newEmailAlias,
  createSession, sessionCookie, getSessionUser, destroySession,
  searchArticles, countArticles, hostOf, originOf,
  ALLOW_SIGNUP, INBOUND_DOMAIN, APK_FILE, EXT_XPI_FILE, EXT_META_FILE,
  INBOUND_MAILBOX: inbound.enabled() ? inbound.cfg.user : '',
};

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const parts = url.pathname.split('/').filter(Boolean); // e.g. ['api','articles','abc']

  try {
    if (parts[0] !== 'api') return await web.handle(ctx, req, res, url);
  } catch (e) {
    console.error(e);
    res.writeHead(500, { 'Content-Type': 'text/plain' });
    return res.end('internal error');
  }

  // CORS — the Firefox extension posts from arbitrary page origins.
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET,POST,PATCH,DELETE,OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');
  if (req.method === 'OPTIONS') { res.writeHead(204); res.end(); return; }

  // ---- inbound email webhook (Postmark-style JSON) — shared-secret auth,
  // routed to an account by the recipient alias. Always 200 for delivered
  // mail we choose to drop, so the provider doesn't retry or bounce.
  if (req.method === 'POST' && parts[1] === 'inbound-email' && parts.length === 2) {
    if (!INBOUND_SECRET) return json(res, 404, { error: 'inbound email not configured' });
    const given = url.searchParams.get('secret') || '';
    if (!given || !crypto.timingSafeEqual(sha256(given), sha256(INBOUND_SECRET))) {
      return json(res, 403, { error: 'bad secret' });
    }
    try {
      const b = JSON.parse(await readBody(req) || '{}');
      const candidates = [];
      for (const field of ['ToFull', 'CcFull', 'BccFull']) {
        for (const t of Array.isArray(b[field]) ? b[field] : []) {
          if (t && t.Email) candidates.push(String(t.Email));
        }
      }
      if (b.OriginalRecipient) candidates.push(String(b.OriginalRecipient));
      let target = null;
      for (const c of candidates) {
        target = store.userByAlias(c.toLowerCase().split('@')[0]);
        if (target) break;
      }
      if (!target) return json(res, 200, { ok: true, dropped: 'unknown recipient' });

      // idempotent per message: providers may retry delivery
      const messageId = sanitizeString(b.MessageID) ||
        crypto.createHash('sha256').update(`${b.From}|${b.Subject}|${b.Date}`).digest('hex').slice(0, 24);
      const { article } = saveEmailArticle({
        userId: target.id,
        messageId,
        subject: b.Subject,
        from: (b.FromFull && (b.FromFull.Name || b.FromFull.Email)) || b.From || null,
        date: b.Date,
        html: b.HtmlBody,
        text: b.TextBody,
      });
      return json(res, 200, { ok: true, id: article.id });
    } catch (e) {
      if (e instanceof SyntaxError) return json(res, 400, { error: 'invalid JSON body' });
      console.error(e);
      return json(res, 500, { error: 'internal error' });
    }
  }

  // ---- login: exchange username/password for the account's API token, so
  // devices can sign in without the user hand-copying the token.
  if (req.method === 'POST' && parts[1] === 'login' && parts.length === 2) {
    try {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const u = findUserByName(String(b.username || '').trim());
      if (!u || !verifyPassword(u.passwordHash, String(b.password || ''))) {
        await new Promise((r) => setTimeout(r, 300));
        return json(res, 401, { error: 'wrong username or password' });
      }
      return json(res, 200, {
        token: u.token,
        username: u.username,
        emailAddress: INBOUND_DOMAIN ? `${u.emailAlias}@${INBOUND_DOMAIN}` : null,
      });
    } catch (e) {
      if (e instanceof SyntaxError) return json(res, 400, { error: 'invalid JSON body' });
      throw e;
    }
  }

  // ---- episode cover art (sharedEpisodeArt): public, see ART_DIR.
  if (req.method === 'GET' && parts[1] === 'art' && parts.length === 3 && ART_NAME.test(parts[2])) {
    const file = path.join(ART_DIR, parts[2]);
    if (!fs.existsSync(file)) return json(res, 404, { error: 'not found' });
    res.writeHead(200, {
      'Content-Type': 'image/jpeg',
      'Cache-Control': 'public, max-age=31536000, immutable', // the name is the content hash
    });
    return fs.createReadStream(file).pipe(res);
  }

  // auth: bearer token (devices) or session cookie (web UI)
  const auth = req.headers.authorization || '';
  const presented = auth.startsWith('Bearer ') ? auth.slice(7).trim() : '';
  const user = presented ? findUserByToken(presented) : getSessionUser(req);
  if (!user) return json(res, 401, { error: 'unauthorized' });

  try {
    // ---- health
    if (req.method === 'GET' && parts[1] === 'health') {
      return json(res, 200, {
        ok: true,
        articles: store.articleCount(user.id),
        highlights: store.highlightCount(user.id),
      });
    }

    // ---- full-account export (articles incl. HTML + all highlights)
    // Streamed row by row: a full account is far larger than this machine's
    // heap, so it is never assembled in memory. No Content-Length (chunked).
    if (req.method === 'GET' && parts[1] === 'export.json' && parts.length === 2) {
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Content-Disposition': 'attachment; filename="earmark-export.json"',
        'Cache-Control': 'no-store',
      });
      try {
        await streamExport(res, user);
      } catch (e2) {
        // Headers are long gone, so this cannot become a 5xx. Abort instead:
        // the truncated JSON won't parse, so a consumer fails loudly rather
        // than trusting a half-file.
        console.error('export failed midstream:', e2.message);
        res.destroy();
      }
      return;
    }

    // ---- same data, line-delimited: the format to back up with (see above)
    if (req.method === 'GET' && parts[1] === 'export.ndjson' && parts.length === 2) {
      res.writeHead(200, {
        'Content-Type': 'application/x-ndjson; charset=utf-8',
        'Content-Disposition': 'attachment; filename="earmark-export.ndjson"',
        'Cache-Control': 'no-store',
      });
      try {
        await streamExportNdjson(res, user);
      } catch (e) {
        // Abort rather than end cleanly: every line of a truncated NDJSON file
        // still parses, so the missing "end" trailer is the only thing that
        // tells a backup script the file is incomplete.
        console.error('export failed midstream:', e.message);
        res.destroy();
      }
      return;
    }

    // ---- Android APK hosting: POST uploads a build (streamed to the data
    // dir, so it survives deploys); the web UI serves it at GET /app.apk.
    // Additional named APKs (e.g. a TTS engine) live at /apk/<name>.
    if (req.method === 'POST' && (
      (parts[1] === 'app.apk' && parts.length === 2) ||
      (parts[1] === 'apk' && parts.length === 3)
    )) {
      const target = parts[1] === 'app.apk'
        ? APK_FILE
        : (/^[a-z0-9-]{1,64}$/.test(parts[2]) ? path.join(DATA_DIR, `apk-${parts[2]}.apk`) : null);
      if (!target) return json(res, 400, { error: 'bad apk name (use a-z, 0-9, -)' });
      const tmp = target + '.tmp';
      const out = fs.createWriteStream(tmp);
      let size = 0;
      await new Promise((resolve, reject) => {
        req.on('data', (c) => {
          size += c.length;
          if (size > 200 * 1024 * 1024) { reject(new Error('apk too large')); req.destroy(); }
        });
        req.on('error', reject);
        out.on('error', reject);
        out.on('finish', resolve);
        req.pipe(out);
      });
      fs.renameSync(tmp, target);
      // App uploads carry version metadata so clients can offer updates. The
      // main app's sits in app-apk.json; a named one's (e.g. the podcast app,
      // /apk/podcasts) beside its file, read by GET /api/app-version?app=<name>.
      if (target === APK_FILE || url.searchParams.has('versionCode')) {
        const metaFile = target === APK_FILE ? APK_META_FILE : target.replace(/\.apk$/, '.json');
        const meta = {
          versionName: sanitizeString(url.searchParams.get('versionName'), 32) || null,
          versionCode: parseInt(url.searchParams.get('versionCode') || '0', 10) || 0,
          size,
          uploadedAt: Date.now(),
        };
        fs.writeFileSync(metaFile, JSON.stringify(meta));
      }
      return json(res, 201, { ok: true, size });
    }

    // ---- latest app version (for the in-app update check)
    if (req.method === 'GET' && parts[1] === 'app-version' && parts.length === 2) {
      const app = url.searchParams.get('app');
      if (app && !/^[a-z0-9-]{1,64}$/.test(app)) return json(res, 400, { error: 'bad app name' });
      const metaFile = app ? path.join(DATA_DIR, `apk-${app}.json`) : APK_META_FILE;
      if (!fs.existsSync(metaFile)) return json(res, 404, { error: 'no app uploaded' });
      return json(res, 200, JSON.parse(fs.readFileSync(metaFile, 'utf8')));
    }

    // ---- Firefox extension hosting: POST uploads a Mozilla-signed .xpi; the
    // server then serves it at GET /extension.xpi and advertises it in the
    // update manifest at GET /extension/updates.json so Firefox auto-updates.
    if (req.method === 'POST' && parts[1] === 'extension.xpi' && parts.length === 2) {
      const tmp = EXT_XPI_FILE + '.tmp';
      const out = fs.createWriteStream(tmp);
      let size = 0;
      const hash = crypto.createHash('sha256');
      await new Promise((resolve, reject) => {
        req.on('data', (c) => {
          size += c.length; hash.update(c);
          if (size > 50 * 1024 * 1024) { reject(new Error('xpi too large')); req.destroy(); }
        });
        req.on('error', reject);
        out.on('error', reject);
        out.on('finish', resolve);
        req.pipe(out);
      });
      fs.renameSync(tmp, EXT_XPI_FILE);
      const meta = {
        version: sanitizeString(url.searchParams.get('version'), 32) || null,
        sha256: hash.digest('hex'),
        size,
        uploadedAt: Date.now(),
      };
      fs.writeFileSync(EXT_META_FILE, JSON.stringify(meta));
      return json(res, 201, { ok: true, size, version: meta.version });
    }

    // ---- current account
    if (req.method === 'GET' && parts[1] === 'me' && parts.length === 2) {
      return json(res, 200, {
        username: user.username,
        token: user.token,
        emailAddress: INBOUND_DOMAIN ? `${user.emailAlias}@${INBOUND_DOMAIN}` : null,
        createdAt: user.createdAt,
      });
    }

    // ---- articles collection
    if (parts[1] === 'articles' && parts.length === 2) {
      if (req.method === 'GET') {
        const num = (k) => parseInt(url.searchParams.get(k) || '0', 10) || 0;
        const list = searchArticles(user, {
          includeArchived: url.searchParams.get('includeArchived') === '1',
          since: num('since'),
          q: url.searchParams.get('q') || '',
          domain: url.searchParams.get('domain') || '',
          highlighted: url.searchParams.get('highlighted') === '1',
          minWords: num('minWords'),
          maxWords: num('maxWords'),
          minHighlights: num('minHighlights'),
          // Same filter the web UI's "Saved from" offers: how the article was
          // saved ('kindle', 'android-share', 'email', …). Comma-separated.
          sources: (url.searchParams.get('source') || '')
            .split(',').map((x) => x.trim()).filter(Boolean),
          // Badly-saved articles (quality.js): ?problems=1 for just those, =0
          // to leave them out. The Android app asks for everything and sorts
          // them out itself, since each article carries the flag.
          problemsOnly: url.searchParams.get('problems') === '1',
          // The podcast app (Hark) syncs only episodes.
          podcastsOnly: url.searchParams.get('podcasts') === '1',
          excludeProblems: url.searchParams.get('problems') === '0',
          limit: num('limit'),
        });
        return json(res, 200, { articles: list.map(pubArticleMeta) });
      }
      if (req.method === 'POST') {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const artUrl = sanitizeString(b.url);
        const html = typeof b.html === 'string' ? b.html : '';
        if (!artUrl || !html) return json(res, 400, { error: 'url and html are required' });
        const now = Date.now();
        const image = sanitizeString(b.image, 2000);
        const pub = typeof b.publishedAt === 'number' ? b.publishedAt
          : (b.publishedAt ? Date.parse(String(b.publishedAt)) : NaN);
        const fields = withSkipRules(user.id, {
          title: sanitizeString(b.title) || artUrl,
          byline: sanitizeString(b.byline),
          siteName: sanitizeString(b.siteName),
          excerpt: sanitizeString(b.excerpt),
          html,
          textContent: typeof b.textContent === 'string' ? b.textContent : null,
          imageUrl: image && /^https?:\/\//i.test(image) ? image : null,
          publishedAt: Number.isFinite(pub) && pub > 0 && pub < now + 86400000 ? pub : null,
          updatedAt: now,
        }, artUrl);
        // A YouTube page captured by the browser is only its footer; the video's
        // words are in its captions. Fetched here, before anything is stored, so
        // the footer never replaces a transcript. A capture that already has
        // real text (an importer's transcript) is left as it came.
        let fromYouTube = false;
        const ytId = youtube.videoIdOf(artUrl);
        if (ytId && (fields.textContent || String(fields.html).replace(/<[^>]+>/g, ' ')).trim().length < 3000) {
          try {
            const { transcript, ...video } = await youtube.fetchVideoArticle(ytId);
            Object.assign(fields, withSkipRules(user.id, { ...video, updatedAt: now }, artUrl));
            fromYouTube = true;
            console.log(`youtube: ${artUrl} saved as its ${transcript ? 'transcript' : 'description'}`);
          } catch (e) {
            console.log(`youtube: no transcript for ${artUrl} (${e.message}) — keeping the page capture`);
          }
        }
        // Keep the extension's captured page (only sent for weak parses) as the
        // raw source, so those — the ones most likely to be mis-parsed — can be
        // reparsed and shown in the original. A normal, clean save sends none and
        // we store nothing (reparse re-fetches the URL instead).
        if (!fromYouTube && typeof b.fallbackHtml === 'string' && b.fallbackHtml.trim()) {
          fields.sourceHtml = b.fallbackHtml.slice(0, SOURCE_CAP);
        }
        let a = store.articleByUrl(user.id, artUrl);
        // Automatic re-save: the extension noticed a phone save open in a tab
        // and captured it, without being asked. Unlike a deliberate save it may
        // only ever improve an article, so it backs off whenever replacing the
        // content could lose something.
        if (b.autoResave === true) {
          const curLen = a ? (a.textContent || '').length : 0;
          const capLen = (fields.textContent || String(fields.html).replace(/<[^>]+>/g, ' ')).trim().length;
          // A flagged article (403, consent wall, never parsed) is worth
          // replacing however it was saved: there is nothing there to lose.
          const flagged = a ? !!store.articleProblem(a.id) : false;
          const skipped = !a ? 'not saved'
            : (a.source !== 'android-share' && !flagged) ? 'already re-saved'
            // highlights and reading position are anchored to paragraph indices
            : store.highlightCountForArticle(a.id) > 0 ? 'has highlights'
            // a consent wall or teaser must not replace a copy that was fine
            : curLen >= 1000 && capLen < curLen * 0.8 ? 'capture is shorter'
            : null;
          if (skipped) return json(res, 200, { skipped, id: a ? a.id : null });
          console.log(`auto re-save from browser ${artUrl} (${curLen} → ${capLen} chars)`);
        }
        if (a) {
          store.updateArticleContent(a.id, fields);
          // The row may have been a highlight stub (quotes only, no page). It
          // now holds a real capture, so stop treating it as one — otherwise
          // the next highlight saved here would overwrite the page with quotes.
          if (a.source === HIGHLIGHT_STUB) {
            const src = sanitizeString(b.source, 40) || 'browser-page';
            store.setArticleSource(a.id, src);
            // Stubs are archived on arrival; this save asked for the page, so
            // put it back in the inbox rather than leaving it filed away.
            if (a.archived && b.archived !== true) {
              store.patchArticle(a.id, { archived: false, updatedAt: now });
            }
            a = { ...a, source: src, archived: b.archived === true };
          } else {
            // A full-page capture supersedes however this URL was saved
            // before. The case that matters: something shared from the phone
            // (a server-side fetch) re-saved from Firefox to get the rendered
            // version — it now leaves the web UI's "From phone" list.
            const src = sanitizeString(b.source, 40);
            if (src && src !== a.source) {
              store.setArticleSource(a.id, src);
              a = { ...a, source: src };
            }
          }
        } else {
          a = {
            id: newId(), userId: user.id, url: artUrl,
            savedAt: b.savedAt || now,
            archived: b.archived === true, // importers can create straight into the archive
            favorite: false, readParagraph: 0,
            // how it was saved — the extension's page-save posts here; default to
            // that when a client doesn't say. Recorded to help diagnose parse
            // failures (live-DOM captures parse differently from server fetches).
            source: sanitizeString(b.source, 40) || 'browser-page',
            ...fields,
          };
          store.insertArticle(a);
          console.log(`article saved [${a.source}] ${artUrl}`);
        }

        // Pre-compute the server voice for freshly-saved articles (skips
        // archived imports, no-ops when TTS isn't configured, and — for now —
        // when save-time pre-generation is switched off).
        if (!(b.archived === true)) enqueueTtsOnSave(a.id, user.id);

        // LLM rescue: the extension flags saves it thinks it parsed badly by
        // attaching the stripped page HTML. Respond fast with what we have,
        // upgrade the stored article in the background (bumping updatedAt so
        // clients re-sync it).
        if (!fromYouTube && typeof b.fallbackHtml === 'string' && b.fallbackHtml.length > 0 && llm.enabled()) {
          const articleId = a.id;
          llm.extractArticle({ url: artUrl, title: fields.title, pageHtml: b.fallbackHtml })
            .then((better) => {
              if (!better) return;
              const current = store.getArticle(articleId, user.id);
              if (!current) return; // deleted in the meantime
              // Only upgrade if the LLM actually found more than we had.
              const currentLen = (current.textContent || '').length;
              if (better.textContent.length <= currentLen * 1.5 && currentLen > 800) return;
              store.updateArticleContent(articleId, withSkipRules(user.id, {
                title: current.title,
                byline: current.byline,
                siteName: current.siteName,
                excerpt: current.excerpt || better.textContent.slice(0, 300),
                html: better.html,
                textContent: better.textContent,
                updatedAt: Date.now(),
              }, artUrl));
              console.log(`LLM rescue upgraded article ${articleId} (${currentLen} → ${better.textContent.length} chars)`);
            })
            .catch((e) => console.error(`LLM rescue failed for ${articleId}: ${e.message}`));
        }

        return json(res, 201, pubArticle(store.getArticle(a.id, user.id)));
      }
    }

    // ---- bulk archive: archive all inbox articles older than N days
    if (req.method === 'POST' && parts[1] === 'articles' && parts[2] === 'bulk-archive' && parts.length === 3) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const days = Number.isFinite(b.olderThanDays) ? Math.max(0, b.olderThanDays) : 365;
      const now = Date.now();
      const before = now - days * 24 * 60 * 60 * 1000;
      const archived = store.bulkArchiveBefore(user.id, before, now);
      return json(res, 200, { archived, olderThanDays: days });
    }

    // ---- phone saves a browser capture could improve. The extension matches
    // open tabs against this list itself, so ordinary browsing never reports a
    // URL to the server; only a match leads to a (guarded) POST /api/articles.
    // ---- podcast subscriptions: an RSS feed whose new episodes arrive here
    // on their own. Adding one imports nothing (see feeds.js).
    if (parts[1] === 'feeds' && parts.length === 2) {
      if (req.method === 'GET') {
        return json(res, 200, {
          feeds: store.listFeeds(user.id).map(({ userId, etag, lastModified, ...f }) => ({
            ...f,
            autoProcess: f.autoProcess !== 0,
            pending: f.pendingCount ? store.listPendingFeedItems(f.id) : [],
          })),
          intervalMinutes: feeds.POLL_INTERVAL_MS / 60000,
        });
      }
      if (req.method === 'POST') {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const r = await subscribeFeed(user.id, b.url, { autoProcess: b.autoProcess !== false });
        return json(res, r.status, r.body);
      }
    }
    // GET /api/podcasts — the phone's Podcasts tab in one call: the shows
    // (artwork for the show filter), every episode waiting to be picked, and
    // which show each taken episode came from.
    if (req.method === 'GET' && parts[1] === 'podcasts' && parts.length === 2) {
      return json(res, 200, {
        shows: store.listFeeds(user.id).map((f) => ({
          id: f.id, title: f.title || hostOf(f.url), url: f.url, imageUrl: f.imageUrl || null,
          autoProcess: f.autoProcess !== 0, episodes: f.episodes, waiting: f.pendingCount,
        })),
        waiting: store.listUserPendingFeedItems(user.id),
        episodes: store.listUserFeedEpisodes(user.id),
      });
    }
    // POST /api/feeds/import — many at once: {text} is pasted URLs or an OPML
    // export, {autoProcess} applies to every feed added. Feeds are read a few
    // at a time; each gets its own result line, and one bad feed fails alone.
    if (req.method === 'POST' && parts[1] === 'feeds' && parts[2] === 'import' && parts.length === 3) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const urls = feeds.feedUrlsFrom(Array.isArray(b.urls) ? b.urls.join('\n') : b.text);
      if (!urls.length) return json(res, 400, { error: 'no feed URLs found in that' });
      if (urls.length > FEED_IMPORT_MAX) {
        return json(res, 400, { error: `that is ${urls.length} feeds — import at most ${FEED_IMPORT_MAX} at a time` });
      }
      const results = new Array(urls.length);
      let next = 0;
      const worker = async () => {
        while (next < urls.length) {
          const i = next++;
          const r = await subscribeFeed(user.id, urls[i], { autoProcess: b.autoProcess !== false });
          results[i] = r.status < 300
            ? { url: urls[i], ok: true, title: r.body.title, alreadySubscribed: !!r.body.alreadySubscribed }
            : { url: urls[i], ok: false, error: r.body.error };
        }
      };
      await Promise.all(Array.from({ length: Math.min(4, urls.length) }, worker));
      return json(res, 200, { results });
    }
    // PATCH /api/feeds/:id — {autoProcess}: take new episodes by themselves, or
    // leave them waiting to be picked.
    if (req.method === 'PATCH' && parts[1] === 'feeds' && parts.length === 3) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      if (typeof b.autoProcess !== 'boolean') return json(res, 400, { error: 'autoProcess (true/false) is required' });
      const n = store.setFeedAutoProcess(parts[2], user.id, b.autoProcess);
      return json(res, n ? 200 : 404, n ? { ok: true, autoProcess: b.autoProcess } : { error: 'no such feed' });
    }
    // GET /api/feeds/:id/backlog — every episode the show's feed lists,
    // newest first, each marked: processed (has an article), waiting (under
    // New), or available — the back catalogue subscribing left alone, plus
    // anything archived from New. The list is as of the last check of the feed
    // (see feed_catalog); read live only when none is stored yet.
    if (req.method === 'GET' && parts[1] === 'feeds' && parts[3] === 'backlog' && parts.length === 4) {
      const feed = store.getFeed(parts[2], user.id);
      if (!feed) return json(res, 404, { error: 'no such feed' });
      let listed = store.listFeedCatalog(feed.id);
      let art = feed.imageUrl || null;
      if (!listed.length) {
        try {
          const parsed = await readFeed(feed);
          listed = parsed.items;
          art = art || parsed.imageUrl || null;
        } catch (e) {
          return json(res, 502, { error: `could not read the feed: ${e.message}` });
        }
      }
      const states = new Map(store.feedItemStates(feed.id).map((s) => [s.guid, s]));
      const items = listed.map((i) => {
        const s = states.get(i.guid);
        return {
          guid: i.guid, title: i.title || 'Untitled episode', publishedAt: i.publishedAt,
          durationS: i.durationS, imageUrl: i.imageUrl || art,
          state: s && s.articleId ? 'processed' : s && s.pending ? 'waiting' : 'available',
          articleId: (s && s.articleId) || null,
        };
      }).sort((a, b) => (b.publishedAt || 0) - (a.publishedAt || 0));
      return json(res, 200, { feedId: feed.id, title: feed.title || '', items });
    }
    // GET /api/feeds/:id/episodes/notes?guid=… (or ?articleId=… for one
    // already processed) — the episode's show notes, as a small safe subset of
    // HTML. Stored with a waiting episode or the feed's episode list; read
    // from the feed only when neither has it. {notes: ''} when the feed gives
    // none.
    if (req.method === 'GET' && parts[1] === 'feeds' && parts[3] === 'episodes' && parts[4] === 'notes'
        && parts.length === 5) {
      const feed = store.getFeed(parts[2], user.id);
      if (!feed) return json(res, 404, { error: 'no such feed' });
      const articleId = url.searchParams.get('articleId');
      const row = store.getFeedItemNotes(feed.id, { guid: url.searchParams.get('guid') || '', articleId });
      const guid = row ? row.guid : url.searchParams.get('guid') || '';
      if (row && row.notes != null) return json(res, 200, { guid, notes: row.notes });
      if (!guid) return json(res, 404, { error: 'no such episode' });
      let found = store.getFeedCatalogNotes(feed.id, guid);
      if (!found) {
        try {
          found = (await readFeed(feed)).items.find((i) => i.guid === guid);
        } catch (e) {
          return json(res, 502, { error: `could not read the feed: ${e.message}` });
        }
      }
      if (!found) return json(res, 404, { error: 'that episode is no longer in the feed' });
      if (row) store.setFeedItemNotes(feed.id, guid, found.notes);
      return json(res, 200, { guid, notes: found.notes });
    }
    // POST /api/feeds/:id/episodes/(take|dismiss) {guid} — a waiting episode:
    // download and transcribe it now, or stop offering it.
    // .../restore puts an archived (dismissed) one back.
    if (req.method === 'POST' && parts[1] === 'feeds' && parts[3] === 'episodes' && parts.length === 5
        && ['take', 'dismiss', 'restore'].includes(parts[4])) {
      const feed = store.getFeed(parts[2], user.id);
      if (!feed) return json(res, 404, { error: 'no such feed' });
      const b = parseBody(await readBody(req), req.headers['content-type']);
      if (parts[4] === 'restore') {
        const n = store.restorePendingFeedItem(feed.id, String(b.guid || ''));
        return json(res, n ? 200 : 404, n ? { ok: true } : { error: 'that episode cannot be restored' });
      }
      let item = store.getPendingFeedItem(feed.id, String(b.guid || ''));
      // {backlog: true}: an older episode picked from GET .../backlog. Found in
      // the feed again (never trusting a client-sent audio url), put on the
      // waiting list, then taken like any other.
      if (!item && parts[4] === 'take' && b.backlog === true) {
        let found;
        try {
          found = (await readFeed(feed)).items.find((i) => i.guid === String(b.guid || ''));
        } catch (e) {
          return json(res, 502, { error: `could not read the feed: ${e.message}` });
        }
        if (!found) return json(res, 404, { error: 'that episode is no longer in the feed' });
        if (!store.offerFeedItem(feed.id, { ...found, imageUrl: found.imageUrl || feed.imageUrl || '' })) {
          return json(res, 409, { error: 'that episode has already been processed' });
        }
        item = store.getPendingFeedItem(feed.id, found.guid);
      }
      if (!item) return json(res, 404, { error: 'that episode is not waiting' });
      if (parts[4] === 'dismiss') {
        store.clearPendingFeedItem(feed.id, item.guid);
        return json(res, 200, { ok: true });
      }
      let audio;
      try {
        audio = await feeds.fetchEpisode(item.url, AUDIO_IMPORT_MAX_BYTES, incomingFile());
      } catch (e) {
        // Left waiting: a host that is down now may not be later.
        return json(res, 502, { error: `could not download that episode: ${e.message}` });
      }
      const a = await saveFeedEpisode({ feed: { ...feed, imageUrl: feed.imageUrl || '' }, item, audio, picked: true });
      store.clearPendingFeedItem(feed.id, item.guid);
      return json(res, 200, { ok: true, articleId: a ? a.id : null, alreadyHere: !a });
    }
    // POST /api/feeds/check — check every feed now rather than at the next poll.
    if (req.method === 'POST' && parts[1] === 'feeds' && parts[2] === 'check' && parts.length === 3) {
      const taken = await feeds.pollOnce({
        store, onEpisode: saveFeedEpisode, tempFile: incomingFile, maxBytes: AUDIO_IMPORT_MAX_BYTES,
      });
      return json(res, 200, { ok: true, episodes: taken });
    }
    if (req.method === 'DELETE' && parts[1] === 'feeds' && parts.length === 3) {
      const gone = store.deleteFeed(parts[2], user.id);
      return json(res, gone ? 200 : 404, gone ? { ok: true } : { error: 'no such feed' });
    }

    if (req.method === 'GET' && parts[1] === 'resave-candidates' && parts.length === 2) {
      const RESAVE_WINDOW_MS = 90 * 24 * 60 * 60 * 1000;
      // Recent phone saves (a server-side fetch the browser can improve on),
      // plus anything flagged as badly saved whatever its age or origin — a
      // 403 or a consent wall is exactly what opening the page in a logged-in
      // browser fixes, and it is the only repair this asks the user for.
      const byId = new Map();
      for (const a of store.resaveCandidates(user.id, Date.now() - RESAVE_WINDOW_MS)) byId.set(a.id, a);
      for (const a of store.listProblems(user.id)) {
        if (/^https?:/i.test(a.url)) byId.set(a.id, { id: a.id, url: a.url });
      }
      return json(res, 200, { articles: [...byId.values()] });
    }

    // ---- save by URL: create a placeholder immediately and respond fast, then
    // fetch + extract the page in the BACKGROUND so the client never waits on a
    // slow page (which was causing Android share to time out). Used by share.
    if (req.method === 'POST' && parts[1] === 'save-url' && parts.length === 2) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      let artUrl = sanitizeString(b.url, 4000);
      const found = artUrl && artUrl.match(/https?:\/\/[^\s]+/i); // "Title https://…" → URL
      if (found) artUrl = found[0];
      if (!artUrl || !/^https?:\/\//i.test(artUrl)) return json(res, 400, { error: 'a http(s) url is required' });

      const existing = store.articleByUrl(user.id, artUrl);
      if (existing) {
        // A highlight stub holds quotes, not the page — "already saved" would
        // be a lie and the page would never be fetched. Fill it in instead,
        // keeping the id (and so the highlights already hanging off it).
        if (existing.source === HIGHLIGHT_STUB) {
          const src = sanitizeString(b.source, 40) || 'url';
          store.setArticleSource(existing.id, src);
          store.patchArticle(existing.id, { archived: false, updatedAt: Date.now() });
          fillSavedUrl(existing.id, user.id, artUrl); // background fetch + extract
          return json(res, 200, pubArticleMeta(store.getArticle(existing.id, user.id)));
        }
        return json(res, 200, { ...pubArticleMeta(existing), alreadySaved: true });
      }

      const now = Date.now();
      // Both the Android share sheet and the extension's "save link" post here;
      // the client says which via `source` (android-share / browser-link). Falls
      // back to a generic 'url'. Recorded to help diagnose parse failures.
      const source = sanitizeString(b.source, 40) || 'url';
      const a = {
        id: newId(), userId: user.id, url: artUrl, savedAt: now,
        archived: false, favorite: false, readParagraph: 0,
        title: hostOf(artUrl) || artUrl, byline: null, siteName: hostOf(artUrl),
        excerpt: 'Fetching…', html: '<p>Fetching the article…</p>', textContent: 'Fetching…',
        source,
        updatedAt: now,
      };
      store.insertArticle(a);
      console.log(`article saved [${source}] ${artUrl}`);
      fillSavedUrl(a.id, user.id, artUrl); // background fetch + extract
      return json(res, 201, pubArticleMeta(store.getArticle(a.id, user.id)));
    }

    // ---- sleep mode's outside sources (sleep.js). POST /api/sleep/candidate
    // {source, exclude: [urls already offered]} → a random long article not in
    // the library, without saving it. POST /api/sleep/save {url} → saves that
    // one into the ARCHIVE and returns it in full, ready to play.
    if (req.method === 'POST' && parts[1] === 'sleep' && parts[2] === 'candidate' && parts.length === 3) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const source = String(b.source || '');
      if (!sleepSources.SOURCES[source]) return json(res, 400, { error: 'unknown source' });
      const exclude = new Set(Array.isArray(b.exclude) ? b.exclude.filter((u) => typeof u === 'string').slice(0, 500) : []);
      try {
        for (let i = 0; i < 4; i++) {
          const art = await sleepSources.candidate(source, fetchPage, exclude);
          if (!art) break;
          // Already saved (an earlier night's pick, or saved by hand): the
          // phone offers library articles itself, so look further.
          if (store.articleByUrl(user.id, art.url)) { exclude.add(art.url); continue; }
          const { html, textContent, ...meta } = art;
          return json(res, 200, { ...meta, source });
        }
        return json(res, 404, { error: 'no long article found — try again' });
      } catch (e) {
        console.error(`sleep candidate (${source}) failed: ${e.message}`);
        return json(res, 502, { error: e.message });
      }
    }
    if (req.method === 'POST' && parts[1] === 'sleep' && parts[2] === 'save' && parts.length === 3) {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const artUrl = sanitizeString(b.url, 4000);
      const source = artUrl && sleepSources.sourceOf(artUrl);
      if (!source) return json(res, 400, { error: 'not a sleep-mode source url' });
      const existing = store.articleByUrl(user.id, artUrl);
      if (existing) return json(res, 200, pubArticle(existing));
      let art;
      try {
        art = await sleepSources.article(artUrl, fetchPage);
      } catch (e) {
        return json(res, 502, { error: e.message });
      }
      const now = Date.now();
      const a = {
        id: newId(), userId: user.id, url: artUrl, savedAt: now,
        archived: true, favorite: false, readParagraph: 0,
        source: `sleep-${source}`,
        ...withSkipRules(user.id, {
          title: sanitizeString(art.title, 500) || artUrl,
          byline: sanitizeString(art.byline, 200),
          siteName: sanitizeString(art.siteName, 200),
          excerpt: sanitizeString(art.excerpt, 500),
          html: art.html,
          textContent: art.textContent,
          updatedAt: now,
        }, artUrl),
      };
      store.insertArticle(a);
      console.log(`article saved [${a.source}] ${artUrl} (${art.wordCount} words)`);
      return json(res, 201, pubArticle(store.getArticle(a.id, user.id)));
    }

    // ---- single article
    if (parts[1] === 'articles' && parts.length === 3) {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      if (req.method === 'GET') return json(res, 200, { ...pubArticle(a), book: store.bookOfArticle(a.id) });
      if (req.method === 'PATCH') {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        store.patchArticle(a.id, {
          archived: typeof b.archived === 'boolean' ? b.archived : undefined,
          favorite: typeof b.favorite === 'boolean' ? b.favorite : undefined,
          readParagraph: b.readParagraph,
          ttsParagraph: b.ttsParagraph,
          updatedAt: Date.now(),
        });
        if (b.archived === true) dropEpisode(a.id);
        return json(res, 200, pubArticleMeta(store.getArticle(a.id, user.id)));
      }
      if (req.method === 'DELETE') {
        store.deleteArticle(a.id);
        dropEpisode(a.id);
        return json(res, 200, { ok: true });
      }
    }

    // ---- GET /api/articles/:id/episode — the feed episode's audio exactly as
    // transcribed (see keepEpisode). 404 when not kept: the phone then fetches
    // the host's copy.
    if (req.method === 'GET' && parts.length === 4 && parts[1] === 'articles' && parts[3] === 'episode') {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      const file = episodeFile(a.id);
      if (!file) return json(res, 404, { error: 'episode not kept' });
      const ext = path.extname(file).slice(1);
      return sendFileRange(req, res, file, EPISODE_TYPES[ext] || 'application/octet-stream');
    }

    // ---- the server voice, streamed: segment list, then each segment on demand
    if (req.method === 'GET' && parts.length >= 5 && parts[1] === 'articles' && parts[3] === 'audio'
        && (parts[4] === 'segments' || (parts[4] === 'seg' && parts.length === 6))) {
      if (!tts.enabled()) return json(res, 503, { error: 'server TTS not configured' });
      if (parts[4] === 'segments') {
        const a = store.getArticle(parts[2], user.id);
        if (!a) return json(res, 404, { error: 'article not found' });
        const plan = ttsStream.planFor(a);
        if (!plan.segments.length) return json(res, 422, { error: 'no speakable text' });
        return json(res, 200, {
          version: plan.version, paragraphs: plan.paragraphs, segments: plan.segments.map((s) => s.p),
        });
      }
      const k = parseInt(parts[5].replace(/\.opus$/, ''), 10);
      const plan = ttsStream.cachedPlan(parts[2], url.searchParams.get('v') || '', () => store.getArticle(parts[2], user.id));
      if (!plan) return json(res, 409, { error: 'article changed; fetch the segment list again' });
      if (!(k >= 0 && k < plan.segments.length)) return json(res, 404, { error: 'no such segment' });
      try {
        const file = await ttsStream.segment(plan, k);
        const buf = fs.readFileSync(file);
        res.writeHead(200, { 'Content-Type': 'audio/ogg', 'Content-Length': buf.length, 'Cache-Control': 'private, max-age=86400' });
        return res.end(buf);
      } catch (e) {
        return json(res, 502, { error: `synthesis failed: ${e.message}` });
      }
    }

    // ---- server-synthesized audio for an article
    const audioMatch = parts.length === 4 && parts[1] === 'articles' &&
      (parts[3] === 'audio' || parts[3] === 'audio.wav' || parts[3] === 'audio.opus');
    if (audioMatch) {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      const dataFile = audioDataFile(a.id); // '' if not generated

      // GET .../audio → status + timing metadata (kicks off synthesis if absent)
      if (req.method === 'GET' && parts[3] === 'audio') {
        if (dataFile) {
          const meta = readAudioMeta(a.id);
          return json(res, 200, { ready: true, ...meta });
        }
        // ?peek=1: just asking whether it's made (a phone that will stream it
        // otherwise) — don't start making the whole thing.
        if (url.searchParams.get('peek') === '1') return json(res, 200, { ready: false, enabled: tts.enabled(), queued: false, stream: true });
        const queued = enqueueTts(a.id, user.id);
        const p = ttsProgress.get(a.id);
        return json(res, 200, { ready: false, enabled: tts.enabled(), queued, ...(p ? { progress: p } : {}) });
      }

      // GET .../audio.<wav|opus> → stream the audio (Range for seeking)
      if (req.method === 'GET') {
        const ext = parts[3].slice('audio.'.length);
        const file = audioFile(a.id, ext);
        if (!fs.existsSync(file)) return json(res, 404, { error: 'audio not ready' });
        return sendFileRange(req, res, file, ext === 'opus' ? 'audio/ogg' : 'audio/wav');
      }

      // POST .../audio → force (re)generation
      if (req.method === 'POST' && parts[3] === 'audio') {
        if (!tts.enabled()) return json(res, 503, { error: 'server TTS not configured' });
        enqueueTts(a.id, user.id, true);
        return json(res, 202, { queued: true });
      }
    }

    // ---- reparse a mis-parsed article. The user says what's wrong (hint), we
    // re-extract from the raw source (or a fresh fetch) and overwrite the parse.
    // Synchronous so the client gets the result — heuristic is fast, the LLM
    // path can take a few seconds, so clients allow a longer timeout here.
    if (req.method === 'POST' && parts.length === 4 && parts[1] === 'articles' && parts[3] === 'reparse') {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const hint = ['too-short', 'too-long', 'other'].includes(b.hint) ? b.hint : 'other';
      // A podcast transcript has no page to re-extract. What goes wrong with
      // one is where its paragraphs break, so redo those (and find its ads)
      // from the stored text, keeping every word as it is.
      if (a.url.startsWith('audio:') && /<p[^>]+data-t=/.test(a.html || '')) {
        const r = await transcribe.restructureTranscriptHtml(a.html);
        if (!r) return json(res, 200, { ok: false, reason: 'transcript restructuring is not available' });
        store.updateArticleContent(a.id, withSkipRules(user.id, {
          title: a.title, byline: a.byline, siteName: a.siteName,
          // The ads may have moved, so the preview is taken afresh without them.
          excerpt: transcribe.transcriptExcerpt(r.html) || a.excerpt,
          html: r.html, textContent: r.textContent, updatedAt: Date.now(),
        }, a.url));
        store.patchArticle(a.id, { readParagraph: 0, ttsParagraph: 0, updatedAt: Date.now() });
        console.log(`transcript restructured ${a.id} "${a.title}"${describeAds(r.ads)}`);
        return json(res, 200, { ok: true, method: 'transcript', article: pubArticle(store.getArticle(a.id, user.id)) });
      }
      const result = await reparse({
        url: a.url,
        title: a.title,
        hint,
        sourceHtml: store.getArticleSource(a.id, user.id),
        // Measure the parse the user is actually looking at. textContent can be a
        // different measure entirely — for emails it's the message's plain-text
        // part, not the rendered body — which would make "too short" unfixable.
        currentTextLen: textOf(a.html).length,
        // Resolve + adopt the real URL on the way through, so reparsing a save
        // that got stuck on a rate-limited tracker link (429) both fetches the
        // publisher's article and stops pointing at the tracker afterwards.
        fetchUrl: async (u) => {
          const r = await fetchPage(u);
          if (!r.ok) throw new Error(`HTTP ${r.status}`);
          canonicalizeArticleUrl(a.id, user.id, u, r.finalUrl);
          return r.html;
        },
      });
      if (!result.ok) return json(res, 200, { ok: false, reason: result.reason });
      const art = result.article;
      store.updateArticleContent(a.id, withSkipRules(user.id, {
        title: art.title || a.title,
        byline: art.byline != null ? art.byline : a.byline,
        siteName: art.siteName || a.siteName,
        excerpt: art.excerpt || (art.textContent || '').slice(0, 300),
        html: art.html,
        textContent: art.textContent,
        updatedAt: Date.now(),
      }, a.url));
      // The parse changed, so paragraph indices moved — reset read/listen
      // positions rather than leave them pointing into the wrong paragraph.
      store.patchArticle(a.id, { readParagraph: 0, ttsParagraph: 0, updatedAt: Date.now() });
      enqueueTts(a.id, user.id, true);
      return json(res, 200, { ok: true, method: result.method, article: pubArticle(store.getArticle(a.id, user.id)) });
    }

    // ---- raw source for "view original": the captured source if we kept one,
    // else a fresh fetch for a normal web URL.
    if (req.method === 'GET' && parts.length === 4 && parts[1] === 'articles' && parts[3] === 'source') {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      let source = store.getArticleSource(a.id, user.id);
      let kind = source ? (a.url.startsWith('email:') ? 'email' : 'captured') : 'none';
      if (!source && /^https?:\/\//i.test(a.url)) {
        try { source = await fetchPageHtml(a.url); kind = 'web'; } catch { source = ''; }
      }
      return json(res, 200, { url: a.url, kind, hasSource: !!source, source: source || null });
    }

    // ---- public share link for an article
    //
    // POST mints an unguessable slug (or returns the one already in force, so
    // the button is idempotent and a second click can't silently invalidate a
    // link you already sent). DELETE revokes it: the slug is cleared, so every
    // copy of that link dies at once and re-sharing gives a different one.
    if (parts[1] === 'articles' && parts.length === 4 && parts[3] === 'share') {
      // Deliberately NOT getArticle: this endpoint needs one short column, and
      // getArticle drags the article's html and textContent along with it.
      const a = store.articleShareId(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      const link = (shareId) => ({ shareId, url: `${originOf(req)}/p/${shareId}` });
      if (req.method === 'GET') {
        return json(res, 200, a.shareId ? link(a.shareId) : { shareId: null, url: null });
      }
      if (req.method === 'POST') {
        if (a.shareId) return json(res, 200, link(a.shareId));
        // 18 bytes ≈ 144 bits of base64url: not enumerable, and short enough
        // to paste into a message without wrapping.
        const shareId = crypto.randomBytes(18).toString('base64url');
        store.setArticleShareId(parts[2], user.id, shareId);
        return json(res, 201, link(shareId));
      }
      if (req.method === 'DELETE') {
        store.setArticleShareId(parts[2], user.id, null);
        return json(res, 200, { ok: true, shareId: null });
      }
    }

    // ---- highlighted articles related to this one (web reader "Related" panel)
    if (req.method === 'GET' && parts.length === 4 && parts[1] === 'articles' && parts[3] === 'related') {
      const key = `${user.id}:${parts[2]}`;
      const hit = relatedCache.get(key);
      if (hit && Date.now() - hit.at < RELATED_TTL_MS) return json(res, 200, hit.body);
      const body = store.relatedHighlighted(user.id, parts[2]);
      if (!body) return json(res, 404, { error: 'article not found' });
      relatedCache.delete(key);
      relatedCache.set(key, { at: Date.now(), body });
      if (relatedCache.size > 200) relatedCache.delete(relatedCache.keys().next().value);
      return json(res, 200, body);
    }

    // ---- highlights nested under an article
    if (parts[1] === 'articles' && parts.length === 4 && parts[3] === 'highlights') {
      const a = store.getArticle(parts[2], user.id);
      if (!a) return json(res, 404, { error: 'article not found' });
      if (req.method === 'GET') {
        return json(res, 200, { highlights: store.highlightsForArticle(a.id).map(pubHighlight) });
      }
      if (req.method === 'DELETE') {
        const { changes } = store.deleteHighlightsForArticle(a.id, user.id);
        return json(res, 200, { ok: true, deleted: changes });
      }
      if (req.method === 'POST') {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const text = sanitizeString(b.text, 20000);
        if (!text) return json(res, 400, { error: 'text is required' });
        if (b.clientId) {
          const dup = store.highlightByClientId(user.id, sanitizeString(b.clientId));
          if (dup) return json(res, 200, pubHighlight(dup));
        }
        const h = {
          id: newId(),
          userId: user.id,
          clientId: sanitizeString(b.clientId) || null,
          articleId: a.id,
          text,
          note: sanitizeString(b.note, 20000),
          paragraphIndex: Number.isInteger(b.paragraphIndex) ? b.paragraphIndex : null,
          createdAt: b.createdAt || Date.now(),
        };
        store.insertHighlight(h);
        return json(res, 201, pubHighlight(h));
      }
    }

    // ---- document import: a raw PDF, EPUB, MOBI or audio body → an article.
    // /file sniffs the format from the bytes (what the web uploader posts);
    // /pdf, /epub, /mobi and /audio name it explicitly. Audio (a podcast episode
    // shared out of the player) is transcribed in the background: the response
    // is a "Transcribing…" stub that fills in when the transcript lands.
    if (req.method === 'POST' && parts[1] === 'import' && parts.length === 3
        && ['pdf', 'epub', 'mobi', 'file', 'audio'].includes(parts[2])) {
      // What may be audio goes to disk as it arrives; only a document is then
      // read into memory, which its parser needs.
      let buf = null;
      let audio = null;
      if (['file', 'audio'].includes(parts[2])) {
        const file = incomingFile();
        audio = { file, ...await feeds.spoolStream(req, file, AUDIO_IMPORT_MAX_BYTES) };
        if (sniffDocument(readHead(file, 64)) !== 'audio') {
          try {
            if (audio.size > SNIFFED_DOC_MAX_BYTES) {
              return json(res, 413, { error: `that file is over the ${SNIFFED_DOC_MAX_BYTES / 1024 / 1024} MB limit` });
            }
            buf = fs.readFileSync(file);
          } finally {
            try { fs.unlinkSync(file); } catch {}
          }
        }
      } else {
        buf = await readBodyBuffer(req, IMPORT_MAX_BYTES);
      }
      const kind = buf ? sniffDocument(buf) : 'audio';
      if (!kind || (parts[2] !== 'file' && kind !== parts[2])) {
        return json(res, 400, {
          error: parts[2] === 'file' ? 'not a PDF, EPUB, MOBI or audio file' : `not a ${parts[2].toUpperCase()} file`,
        });
      }
      const fallbackName = kind === 'audio' ? 'audio.mp3' : `document.${kind}`;
      const filename = sanitizeString(url.searchParams.get('filename'), 200) || fallbackName;
      if (kind === 'audio') {
        const discard = () => { try { fs.unlinkSync(audio.file); } catch {} };
        if (!transcribe.enabled()) {
          discard();
          return json(res, 503, { error: 'transcription is not configured (set TRANSCRIBE_API_KEY or TTS_API_KEY)' });
        }
        // dedupe on content hash, like the other imports
        const artUrl = 'audio:' + audio.hash.slice(0, 24);
        let a = store.articleByUrl(user.id, artUrl);
        // Already transcribed — don't redo it. Unless the transcript predates
        // paragraph timestamps: the app plays the episode in step with those,
        // and without them it can only estimate from where the text falls. The
        // audio is in hand right now, so re-sharing an old episode is the one
        // moment when fixing that costs nothing but the transcription itself.
        if (a && (a.textContent || '').trim()) {
          const timed = /<p[^>]+data-t=/.test(a.html || '');
          // ...and not if anything is anchored to the current paragraphs: a
          // fresh transcript can word things differently, which would slide
          // every highlight in it.
          const anchored = store.highlightCountForArticle(a.id) > 0;
          if (timed || anchored) { discard(); return json(res, 200, pubArticle(a)); }
          console.log(`re-transcribing ${a.id} "${a.title}" — its transcript has no paragraph times`);
        }
        // Spooled before the article exists so its embedded tags can title it.
        const id = a ? a.id : newId();
        if (sttQueued.has(id)) discard(); else fs.renameSync(audio.file, sttSpoolFile(id));
        if (!a) {
          const meta = transcribe.audioMeta(filename, await transcribe.probeTags(sttSpoolFile(id)));
          const imageUrl = await sharedEpisodeArt(req, sttSpoolFile(id), user.id, meta.siteName);
          a = store.articleByUrl(user.id, artUrl); // the same file may have landed during the probe
          if (!a) {
            const now = Date.now();
            a = {
              id, userId: user.id, url: artUrl,
              savedAt: now, archived: false, favorite: false, readParagraph: 0,
              source: 'audio',
              title: meta.title || transcribe.PLACEHOLDER_TITLE,
              byline: meta.byline, siteName: meta.siteName, imageUrl,
              excerpt: 'Transcribing…',
              html: '<p>Transcribing… A long episode can take a few minutes; the text appears here when it is done.</p>',
              textContent: '', updatedAt: now,
            };
            store.insertArticle(a);
            console.log(`article saved [audio] ${filename} as "${a.title}" (${audio.size} bytes, transcribing)`);
          } else {
            try { fs.unlinkSync(sttSpoolFile(id)); } catch {}
          }
        }
        enqueueTranscription(a.id, user.id, filename);
        return json(res, 202, pubArticle(store.getArticle(a.id, user.id)));
      }
      let parsed;
      try {
        parsed = kind === 'pdf'
          ? await pdf.pdfToArticle(buf, filename)
          : kind === 'mobi'
          ? await mobi.mobiToArticle(buf, filename)
          : await epub.epubToArticle(buf, filename);
      } catch (e) {
        return json(res, 400, { error: `could not parse ${kind.toUpperCase()}: ${e.message}` });
      }
      if (!parsed.textContent.trim()) {
        return json(res, 400, {
          error: kind === 'pdf'
            ? 'no extractable text (scanned/image-only PDF?)'
            : `no extractable text (DRM-protected or image-only ${kind.toUpperCase()}?)`,
        });
      }
      // dedupe on content hash so re-importing the same file updates in place
      const artUrl = `${kind}:` + crypto.createHash('sha256').update(buf).digest('hex').slice(0, 24);
      const now = Date.now();
      let a = store.articleByUrl(user.id, artUrl);
      const fields = withSkipRules(user.id, {
        title: sanitizeString(parsed.title) || filename,
        byline: sanitizeString(parsed.byline, 200) || null,
        siteName: kind.toUpperCase(),
        excerpt: sanitizeString(parsed.textContent.replace(/\s+/g, ' ').trim(), 300),
        html: parsed.html,
        textContent: parsed.textContent.slice(0, 500000),
        updatedAt: now,
      });
      if (a) {
        store.updateArticleContent(a.id, fields);
        if (kind === 'pdf') keepPdfPlace(a, fields.html, now);
      } else {
        a = {
          id: newId(), userId: user.id, url: artUrl,
          savedAt: now, archived: false, favorite: false, readParagraph: 0,
          source: kind,
          ...fields,
        };
        store.insertArticle(a);
        console.log(`article saved [${kind}] ${filename}`);
      }
      return json(res, 201, pubArticle(store.getArticle(a.id, user.id)));
    }

    // ---- Kindle highlights import: one article per book, assembled from the
    // highlights themselves plus whatever surrounding context the scraper
    // could capture (up to two paragraphs either side). The highlight text is
    // also inserted as real highlight rows, so the reader marks it and the
    // highlights pages include it. Posted by browser automation driving
    // read.amazon.com/notebook (see .claude/skills/kindle-import).
    if (req.method === 'POST' && parts[1] === 'import' && parts.length === 3 && parts[2] === 'kindle') {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const title = sanitizeString(b.title, 300);
      if (!title) return json(res, 400, { error: 'title is required' });
      const byline = sanitizeString(b.byline, 200) || null;
      const asin = sanitizeString(b.asin, 20);
      const ctx = (v) => (Array.isArray(v) ? v : [])
        .map((p) => sanitizeString(p, 5000)).filter(Boolean);
      // A runaway highlight — a mis-tap that swept up pages of text — is
      // noise, not a highlight. Anything longer than ~3 book pages is dropped
      // at import, and purged from a book on re-import.
      const KINDLE_MAX_HIGHLIGHT_CHARS = 5000; // ~250-300 words/page * 3
      const hlsIn = (Array.isArray(b.highlights) ? b.highlights : []).map((h) => ({
        text: sanitizeString(h && h.text, 20000),
        before: ctx(h && h.before).slice(-2), // at most two paragraphs either side
        after: ctx(h && h.after).slice(0, 2),
        location: sanitizeString(h && h.location, 60),
        note: sanitizeString(h && h.note, 20000),
      })).filter((h) => h.text && h.text.length <= KINDLE_MAX_HIGHLIGHT_CHARS);
      if (!hlsIn.length) return json(res, 400, { error: 'highlights[] with text is required' });

      // One stable article per book: ASIN when the scraper found one,
      // otherwise a hash of title+author.
      const artUrl = 'kindle:' + (asin ? asin.toUpperCase()
        : crypto.createHash('sha256').update(`${title}|${byline || ''}`).digest('hex').slice(0, 24));

      // Build the body. Each highlight becomes a section: context before, the
      // highlight paragraph (marked at view time by the normal anchoring),
      // context after. Track each highlight's paragraph index for the app.
      // Skip rules deliberately do NOT apply — dropping a context paragraph
      // would break nothing, but dropping a highlight paragraph would orphan
      // its highlight row.
      const sections = [];
      const paraTexts = [];
      let paraCount = 0;
      const hlRows = [];
      for (const h of hlsIn) {
        const parts2 = [];
        // Link the heading back to the exact spot in the Kindle reader when we
        // know the ASIN — this is the whole point of keeping the location.
        if (h.location) {
          const loc = escapeText(h.location);
          parts2.push(asin
            ? `<h2><a href="https://read.amazon.com/?asin=${encodeURIComponent(asin.toUpperCase())}&location=${encodeURIComponent(h.location)}" target="_blank" rel="noopener noreferrer">Location ${loc}</a></h2>`
            : `<h2>Location ${loc}</h2>`);
        }
        for (const p of h.before) { parts2.push(`<p>${escapeText(p)}</p>`); paraTexts.push(p); paraCount++; }
        parts2.push(`<p>${escapeText(h.text)}</p>`); paraTexts.push(h.text);
        hlRows.push({ text: h.text, note: h.note, location: h.location, paragraphIndex: paraCount }); paraCount++;
        for (const p of h.after) { parts2.push(`<p>${escapeText(p)}</p>`); paraTexts.push(p); paraCount++; }
        sections.push(parts2.join('\n'));
      }
      // Highlights photographed into this book (POST /api/highlight-books/
      // highlights) aren't in the Kindle scrape. Keep their sections at the
      // end, and re-point them at their new paragraph.
      const photoMoves = [];
      const existing = store.articleByUrl(user.id, artUrl);
      if (existing) {
        for (const h of store.highlightsForArticle(existing.id)) {
          if (!(h.clientId || '').startsWith('photo-')) continue;
          const parts2 = [];
          if (h.location) parts2.push(`<h2>Page ${escapeText(h.location)}</h2>`);
          parts2.push(`<p>${escapeText(h.text)}</p>`); paraTexts.push(h.text);
          photoMoves.push({ id: h.id, paragraphIndex: paraCount }); paraCount++;
          sections.push(parts2.join('\n'));
        }
      }
      const textContent = paraTexts.join(' ');
      const now = Date.now();
      const fields = {
        title, byline, siteName: 'Kindle',
        excerpt: sanitizeString(hlsIn[0].text.replace(/\s+/g, ' ').trim(), 300),
        html: sections.join('\n<hr>\n'),
        textContent: textContent.slice(0, 500000),
        updatedAt: now,
      };
      let a = store.articleByUrl(user.id, artUrl);
      if (a) {
        // Re-scrape: the new payload is the fuller snapshot — rebuild the body,
        // and purge any previously imported runaway highlights.
        store.updateArticleContent(a.id, fields);
        for (const m of photoMoves) store.setHighlightParagraph(m.id, m.paragraphIndex);
        for (const h of store.highlightsForArticle(a.id)) {
          if (h.clientId && h.clientId.startsWith('kindle-') && h.text.length > KINDLE_MAX_HIGHLIGHT_CHARS) {
            store.deleteHighlight(h.id, user.id);
          }
        }
      } else {
        a = {
          id: newId(), userId: user.id, url: artUrl,
          // Archived on arrival. A book's highlights are a record of something
          // already read, not something waiting to be read — dozens of books
          // landing in the inbox would bury what is actually queued there. They
          // stay fully visible on the highlights page (which ignores archived
          // state) and under /?src=kindle. Set only when the article is FIRST
          // created, so unarchiving a book by hand survives the next re-import.
          savedAt: now, archived: true, favorite: false, readParagraph: 0,
          source: 'kindle',
          ...fields,
        };
        store.insertArticle(a);
      }
      // Highlight rows, deduped by a content-derived clientId so a re-scrape
      // only adds what's new (and never duplicates on retry).
      let added = 0, relocated = 0;
      for (const h of hlRows) {
        const clientId = 'kindle-' + crypto.createHash('sha256')
          .update(`${artUrl}|${h.text}`).digest('hex').slice(0, 24);
        const dup = store.highlightByClientId(user.id, clientId);
        if (dup) {
          // Already imported. Refresh its location anyway, so a book imported
          // before locations were recorded gains them on the next scrape.
          if ((dup.location || null) !== (h.location || null)) {
            store.setHighlightLocation(dup.id, user.id, h.location || null);
            relocated++;
          }
          continue;
        }
        store.insertHighlight({
          id: newId(), userId: user.id, clientId, articleId: a.id,
          text: h.text, note: h.note || null,
          paragraphIndex: h.paragraphIndex, location: h.location || null,
          createdAt: now,
        });
        added++;
      }
      console.log(`article saved [kindle] ${title}: ${hlsIn.length} highlights `
        + `(${added} new, ${relocated} relocated)`);
      return json(res, 201, {
        article: pubArticle(store.getArticle(a.id, user.id)),
        highlights: hlsIn.length,
        highlightsAdded: added,
        highlightsRelocated: relocated,
      });
    }

    // ---- photo highlights: a passage photographed in a printed book.
    //   POST /api/photo/page    <image bytes>  → {paragraphs, page, marked}
    //   POST /api/photo/cover   <image bytes>  → {title, author}
    //   GET  /api/highlight-books              → {books: [{id, title, byline, source, highlights}]}
    //   POST /api/highlight-books/highlights {text, note?, page?, articleId? | title, byline?}
    //        → {article, highlight}. Appends the passage to that book's article
    //          (a Kindle book, or a photo book made here on first use).
    //   POST /api/highlight-books/photo?articleId=… | ?title=…&byline=…  <image bytes>
    //        → the same, after reading the image (marked passage, else its complete paragraphs).
    if (req.method === 'POST' && parts[1] === 'photo' && parts.length === 3
        && (parts[2] === 'page' || parts[2] === 'cover')) {
      let buf;
      try {
        buf = await readBodyBuffer(req, 8 * 1024 * 1024);
      } catch {
        return json(res, 413, { error: 'image is too large' });
      }
      try {
        const r = parts[2] === 'page' ? await photo.readPage(buf) : await photo.readCover(buf);
        return json(res, 200, r);
      } catch (e) {
        console.error(`photo ${parts[2]}: ${e.message}`);
        return json(res, e.status || 502, { error: e.status ? e.message : 'the photo could not be read' });
      }
    }
    if (parts[1] === 'highlight-books' && parts.length === 2 && req.method === 'GET') {
      return json(res, 200, { books: store.highlightBooks(user.id) });
    }
    if (req.method === 'POST' && parts[1] === 'highlight-books' && parts.length === 3 && parts[2] === 'highlights') {
      const b = parseBody(await readBody(req), req.headers['content-type']);
      const r = filePhotoHighlight(user.id, b);
      return json(res, r.status, r.body);
    }
    // One call from the phone's background queue: read the cropped image and
    // file what it says. The passage is whatever the reader marked, else the
    // paragraphs wholly inside the crop (the crop is the selection). Book fields in the
    // query string, image bytes as the body.
    if (req.method === 'POST' && parts[1] === 'highlight-books' && parts.length === 3 && parts[2] === 'photo') {
      let buf;
      try {
        buf = await readBodyBuffer(req, 8 * 1024 * 1024);
      } catch {
        return json(res, 413, { error: 'image is too large' });
      }
      let read;
      try {
        read = await photo.readPage(buf);
      } catch (e) {
        console.error(`photo highlight: ${e.message}`);
        return json(res, e.status || 502, { error: e.status ? e.message : 'the photo could not be read' });
      }
      // The passage: what the reader marked; else the paragraphs wholly inside
      // the crop (not ones cut off at its edges); else all the text in it.
      const whole = read.paragraphs.filter((_, i) => read.complete[i]);
      const text = read.marked || (whole.length ? whole : read.paragraphs).join('\n\n');
      if (!text.trim()) return json(res, 422, { error: 'no text found in the photo' });
      const q = url.searchParams;
      const r = filePhotoHighlight(user.id, {
        text, page: read.page, note: q.get('note') || undefined,
        articleId: q.get('articleId') || undefined,
        title: q.get('title') || undefined, byline: q.get('byline') || undefined,
      });
      if (r.body && typeof r.body === 'object') r.body.marked = !!read.marked;
      return json(res, r.status, r.body);
    }

    // ---- saved views (named filter sets shown as tabs in the clients)
    // ---- skip rules: boilerplate phrases dropped from future saves
    if (parts[1] === 'skip-rules') {
      if (req.method === 'GET' && parts.length === 2) {
        return json(res, 200, { rules: store.listSkipRules(user.id) });
      }
      if (req.method === 'POST' && parts.length === 2) {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const phrase = String(b.phrase || '').replace(/\s+/g, ' ').trim();
        const err = skip.phraseError(phrase);
        if (err) return json(res, 400, { error: `phrase ${err}` });
        const rule = { id: newId(), userId: user.id, phrase, createdAt: Date.now() };
        try {
          store.insertSkipRule(rule);
        } catch (e) {
          if (/UNIQUE/i.test(e.message)) return json(res, 409, { error: 'you already have that rule' });
          throw e;
        }
        // Rules are not retroactive; report how many saved articles contain the
        // phrase so an over-broad one is obvious before it eats future saves.
        return json(res, 201, {
          id: rule.id, phrase, hits: 0, createdAt: rule.createdAt,
          existingMatches: store.countArticlesContaining(user.id, phrase),
        });
      }
      if (req.method === 'DELETE' && parts.length === 3) {
        const { changes } = store.deleteSkipRule(parts[2], user.id);
        if (!changes) return json(res, 404, { error: 'rule not found' });
        return json(res, 200, { ok: true });
      }
    }

    // ---- books: articles grouped as chapters, in reading order.
    //   GET    /api/books                       every book, chapter ids in order
    //   POST   /api/books {title, articleIds?}  new book
    //   GET    /api/books/:id                   the book with its chapters' list fields
    //   PATCH  /api/books/:id {title?, chapters?: [ids in order]}
    //   DELETE /api/books/:id                   ungroups; the articles stay
    //   POST   /api/books/:id/chapters {articleId}   append (moves it out of any other book)
    //   DELETE /api/books/:id/chapters/:articleId
    //   POST   /api/books/:id/archive {archived}     archive/unarchive every chapter
    if (parts[1] === 'books') {
      const now = Date.now();
      const owned = (aid) => {
        const s = typeof aid === 'string' ? store.articleState(aid) : null;
        return !!s && s.userId === user.id;
      };
      const cleanIds = (v) => {
        if (!Array.isArray(v)) return null;
        const ids = [...new Set(v.filter((x) => typeof x === 'string'))];
        return ids.every(owned) ? ids : null;
      };
      if (parts.length === 2) {
        if (req.method === 'GET') return json(res, 200, { books: store.listBooks(user.id) });
        if (req.method === 'POST') {
          const b = parseBody(await readBody(req), req.headers['content-type']);
          const title = (sanitizeString(b.title, 300) || '').trim();
          if (!title) return json(res, 400, { error: 'title is required' });
          const ids = b.articleIds === undefined ? [] : cleanIds(b.articleIds);
          if (!ids) return json(res, 400, { error: 'articleIds must be ids of your articles' });
          const book = store.createBook(user.id, newId(), title, now);
          if (ids.length) store.setBookChapters(book.id, ids, now);
          return json(res, 201, store.getBook(book.id, user.id));
        }
      }
      const book = parts.length >= 3 ? store.getBook(parts[2], user.id) : null;
      if (parts.length >= 3 && !book) return json(res, 404, { error: 'book not found' });
      if (parts.length === 3) {
        if (req.method === 'GET') return json(res, 200, book);
        if (req.method === 'PATCH') {
          const b = parseBody(await readBody(req), req.headers['content-type']);
          if (b.title !== undefined) {
            const title = (sanitizeString(b.title, 300) || '').trim();
            if (!title) return json(res, 400, { error: 'title cannot be empty' });
            store.renameBook(book.id, title, now);
          }
          if (b.chapters !== undefined) {
            const ids = cleanIds(b.chapters);
            if (!ids) return json(res, 400, { error: 'chapters must be ids of your articles' });
            store.setBookChapters(book.id, ids, now);
          }
          return json(res, 200, store.getBook(book.id, user.id));
        }
        if (req.method === 'DELETE') {
          store.deleteBook(book.id);
          return json(res, 200, { ok: true });
        }
      }
      if (parts[3] === 'chapters') {
        if (req.method === 'POST' && parts.length === 4) {
          const b = parseBody(await readBody(req), req.headers['content-type']);
          if (!owned(b.articleId)) return json(res, 400, { error: 'articleId must be one of your articles' });
          store.addBookChapter(book.id, b.articleId, now);
          return json(res, 200, store.getBook(book.id, user.id));
        }
        if (req.method === 'DELETE' && parts.length === 5) {
          if (!book.chapters.some((c) => c.id === parts[4])) return json(res, 404, { error: 'not a chapter of this book' });
          store.removeBookChapter(parts[4], now);
          return json(res, 200, store.getBook(book.id, user.id));
        }
      }
      if (req.method === 'POST' && parts.length === 4 && parts[3] === 'archive') {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        if (typeof b.archived !== 'boolean') return json(res, 400, { error: 'archived must be true or false' });
        const changed = store.archiveBook(book.id, b.archived, now);
        return json(res, 200, { changed });
      }
      return json(res, 404, { error: 'not found' });
    }

    if (parts[1] === 'views') {
      if (req.method === 'GET' && parts.length === 2) {
        return json(res, 200, { views: store.listViews(user.id).map(({ userId, ...v }) => v) });
      }
      if (req.method === 'POST' && parts.length === 2) {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const name = sanitizeString(b.name, 64);
        if (!name || !name.trim()) return json(res, 400, { error: 'name is required' });
        const f = b.filters && typeof b.filters === 'object' ? b.filters : {};
        const filters = {
          q: sanitizeString(f.q, 200) || '',
          domain: sanitizeString(f.domain, 200) || '',
          highlighted: f.highlighted === true,
          minWords: Number.isInteger(f.minWords) && f.minWords > 0 ? f.minWords : 0,
          maxWords: Number.isInteger(f.maxWords) && f.maxWords > 0 ? f.maxWords : 0,
          minHighlights: Number.isInteger(f.minHighlights) && f.minHighlights > 0 ? f.minHighlights : 0,
          includeArchived: f.includeArchived === true,
          // Article state, so a view can pin itself to the inbox / the archive /
          // favorites the same way the web search's state filter does.
          archivedOnly: f.archivedOnly === true,
          favoriteOnly: f.favoriteOnly === true,
          // Save-source restriction (e.g. ['android-share']); empty = any.
          sources: Array.isArray(f.sources)
            ? f.sources.filter((s) => typeof s === 'string' && s).map((s) => s.slice(0, 40)).slice(0, 8)
            : [],
        };
        const v = { id: newId(), userId: user.id, name: name.trim(), filters, createdAt: Date.now() };
        store.insertView(v);
        return json(res, 201, { id: v.id, name: v.name, filters: v.filters, createdAt: v.createdAt });
      }
      if (req.method === 'DELETE' && parts.length === 3) {
        const { changes } = store.deleteView(parts[2], user.id);
        if (!changes) return json(res, 404, { error: 'view not found' });
        return json(res, 200, { ok: true });
      }
    }

    // ---- highlights collection / export / delete
    if (parts[1] === 'highlights') {
      // Save a highlight against a URL rather than an article id — the
      // extension's "save selection" path, for a page that was never saved.
      // Attaches to the article if we already have it, otherwise mints a stub.
      if (req.method === 'POST' && parts.length === 2) {
        const b = parseBody(await readBody(req), req.headers['content-type']);
        const text = (sanitizeString(b.text, 20000) || '').trim();
        if (!text) return json(res, 400, { error: 'text is required' });
        let artUrl = sanitizeString(b.url, 4000);
        if (!artUrl || !/^https?:\/\//i.test(artUrl)) {
          return json(res, 400, { error: 'a http(s) url is required' });
        }
        artUrl = artUrl.trim();
        // Dedupe before touching the article, so a retried save can't leave a
        // second stub behind.
        const clientId = sanitizeString(b.clientId);
        if (clientId) {
          const dup = store.highlightByClientId(user.id, clientId);
          if (dup) return json(res, 200, { ...pubHighlight(dup), alreadySaved: true });
        }

        const now = Date.now();
        let a = store.articleByUrl(user.id, artUrl);
        const createdArticle = !a;
        if (!a) {
          a = {
            id: newId(), userId: user.id, url: artUrl, savedAt: now,
            archived: true, favorite: false, readParagraph: 0,
            title: sanitizeString(b.title) || hostOf(artUrl) || artUrl,
            byline: null, siteName: sanitizeString(b.siteName) || hostOf(artUrl),
            excerpt: text.slice(0, 300),
            html: '', textContent: '',
            source: HIGHLIGHT_STUB,
            updatedAt: now,
          };
          store.insertArticle(a);
          console.log(`highlight stub created ${artUrl}`);
        }
        const h = {
          id: newId(),
          userId: user.id,
          clientId: clientId || null,
          articleId: a.id,
          text,
          note: sanitizeString(b.note, 20000),
          paragraphIndex: null,
          createdAt: Number.isFinite(b.createdAt) ? b.createdAt : now,
        };
        store.insertHighlight(h);
        if (a.source === HIGHLIGHT_STUB) rebuildStubBody(a);
        return json(res, 201, {
          ...pubHighlight(h),
          articleTitle: a.title,
          articleUrl: a.url,
          createdArticle,
        });
      }
      if (req.method === 'GET' && parts.length === 2) {
        return json(res, 200, { highlights: store.highlightsForUser(user.id).map(pubHighlight) });
      }
      if (req.method === 'GET' && parts.length === 3 && parts[2] === 'export.md') {
        const byArticle = new Map();
        for (const h of store.highlightsForUser(user.id)) {
          if (!byArticle.has(h.articleId)) byArticle.set(h.articleId, []);
          byArticle.get(h.articleId).push(h);
        }
        let md = '# Highlights\n';
        for (const hs of byArticle.values()) {
          const head = hs[0];
          md += `\n## ${head.articleTitle || 'Unknown article'}\n`;
          if (head.articleByline) md += `${head.articleByline}\n`;
          // A kindle: URL is our own key, not a link anyone can follow — show
          // the book's Kindle reader address instead.
          const kAsin = /^kindle:(.+)$/i.exec(head.articleUrl || '');
          if (kAsin) md += `Kindle · https://read.amazon.com/?asin=${encodeURIComponent(kAsin[1])}\n`;
          else if (head.articleUrl) md += `${head.articleUrl}\n`;
          // Kindle highlights carry a location: sort by it so the export reads
          // in book order rather than in the order the scraper happened to run.
          const inBookOrder = hs.every((h) => h.location) &&
            hs.slice().sort((x, y) => Number(x.location) - Number(y.location));
          for (const h of (inBookOrder || hs.slice().sort((x, y) => x.createdAt - y.createdAt))) {
            md += `\n> ${h.text.replace(/\n/g, '\n> ')}\n`;
            if (h.location) {
              md += kAsin
                ? `\n[Location ${h.location}](https://read.amazon.com/?asin=${encodeURIComponent(kAsin[1])}&location=${encodeURIComponent(h.location)})\n`
                : `\nLocation ${h.location}\n`;
            }
            if (h.note) md += `\n${h.note}\n`;
          }
        }
        res.writeHead(200, { 'Content-Type': 'text/markdown; charset=utf-8' });
        return res.end(md);
      }
      if (req.method === 'DELETE' && parts.length === 3) {
        const { changes } = store.deleteHighlight(parts[2], user.id);
        if (!changes) return json(res, 404, { error: 'highlight not found' });
        return json(res, 200, { ok: true });
      }
    }

    return json(res, 404, { error: 'not found' });
  } catch (e) {
    if (e instanceof SyntaxError) return json(res, 400, { error: 'invalid JSON body' });
    console.error(e);
    return json(res, 500, { error: 'internal error' });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`ReadLater server listening on http://0.0.0.0:${PORT}`);
  const users = store.userCount();
  if (users === 0) {
    console.log(`No accounts yet — open http://localhost:${PORT}/signup in a browser to create one.`);
    if (LEGACY_TOKEN) console.log('The first account will adopt the existing API token and any existing articles.');
  } else {
    console.log(`${users} account(s). Each account's API token is on its /settings page.`);
  }
  if (INBOUND_SECRET) {
    console.log(`Email-to-save enabled${INBOUND_DOMAIN ? ` for @${INBOUND_DOMAIN}` : ''} — webhook at /api/inbound-email`);
  }
  feeds.start({ store, onEpisode: saveFeedEpisode, tempFile: incomingFile, maxBytes: AUDIO_IMPORT_MAX_BYTES });
  // Archiving happens on every client; catching up hourly is soon enough.
  sweepEpisodes();
  setInterval(sweepEpisodes, 60 * 60 * 1000).unref();
  // Flagged saves the server can fix by itself (YouTube videos, for now). Not
  // right at boot, for the same reason feeds wait: let first syncs go first.
  const repair = () => repairProblems().catch((e) => console.error(`problems: repair failed (${e.message})`));
  setTimeout(repair, 2 * 60 * 1000).unref();
  setInterval(repair, REPAIR_INTERVAL_MS).unref();
  // Topic cards for the /topics search, kept current in the background.
  topics.startWorker(store);
  const feedCount = store.listAllFeeds().length;
  if (feedCount) {
    console.log(`feeds: ${feedCount} podcast subscription(s), checked every ${feeds.POLL_INTERVAL_MS / 60000} min`);
  }
  if (!inbound.start({ saveEmailArticle, findUserByName, crypto })) {
    console.log('IMAP inbox polling disabled (set READLATER_IMAP_HOST, _USER, _PASS ' +
      'and _SAVE_TO_EARMARK_USER to enable)');
  }
});

'use strict';
/**
 * Streamed server voice: an article's audio made segment by segment as the
 * phone plays it, instead of all at once before it can start.
 *
 *   GET /api/articles/:id/audio/segments   → { version, paragraphs, segments: [p, ...] }
 *   GET /api/articles/:id/audio/seg/:k?v=  → segment k as Ogg Opus (made on demand)
 *
 * Asking for segment k also starts the next AHEAD segments, so the phone's
 * next requests usually find them made. Nothing past that is made: stop
 * listening twenty minutes into an hour and the rest is never paid for.
 * [version] is a hash of the segment texts; a segment asked for under another
 * version (the article changed since the list) is refused with 409.
 *
 * Files: <audioDir>/seg/<id>-<version>/<k>.opus, swept after a few idle days.
 */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const tts = require('./tts');

const AHEAD = 10;                       // segments started beyond the one asked for
const CONCURRENCY = Math.max(1, parseInt(process.env.TTS_CONCURRENCY || '8', 10) || 8);
const KEEP_MS = 3 * 24 * 60 * 60 * 1000; // idle stream dirs older than this are swept
const PLANS_KEPT = 20;

let segRoot = '';
const plans = new Map();   // `${id}:${version}` -> plan (LRU)
const jobs = new Map();    // `${id}:${version}:${k}` -> Promise<file>
const queue = [];          // pending { key, run }
let running = 0;

function init(audioDir) {
  segRoot = path.join(audioDir, 'seg');
  fs.mkdirSync(segRoot, { recursive: true });
  sweep();
  setInterval(sweep, 60 * 60 * 1000).unref();
}

/** The article's segments, under a version naming their exact texts. */
function planFor(article) {
  const { paragraphs, segments } = tts.segmentsOf(article);
  const version = crypto.createHash('sha256')
    .update(tts.cfg().voice + '\n' + segments.map((s) => `${s.p}\t${s.text}`).join('\n'))
    .digest('hex').slice(0, 12);
  const plan = { id: article.id, version, paragraphs, segments };
  const key = `${article.id}:${version}`;
  plans.delete(key);
  plans.set(key, plan);
  while (plans.size > PLANS_KEPT) plans.delete(plans.keys().next().value);
  return plan;
}

/** A plan by id + version, loading the article only when it isn't cached. */
function cachedPlan(id, version, loadArticle) {
  const hit = plans.get(`${id}:${version}`);
  if (hit) return hit;
  const a = loadArticle();
  if (!a) return null;
  const plan = planFor(a);
  return plan.version === version ? plan : null;
}

const dirOf = (plan) => path.join(segRoot, `${plan.id}-${plan.version}`);
const fileOf = (plan, k) => path.join(dirOf(plan), `${k}.opus`);

function pump() {
  while (running < CONCURRENCY && queue.length) {
    const job = queue.shift();
    running++;
    job.run().finally(() => { running--; pump(); });
  }
}

/** Promise of segment k's file; queued at the front when [urgent]. */
function ensure(plan, k, urgent) {
  const key = `${plan.id}:${plan.version}:${k}`;
  const file = fileOf(plan, k);
  if (jobs.has(key)) {
    if (urgent) { // asked for now: jump the queue if it hasn't started
      const i = queue.findIndex((j) => j.key === key);
      if (i > 0) queue.unshift(...queue.splice(i, 1));
    }
    return jobs.get(key);
  }
  if (fs.existsSync(file)) return Promise.resolve(file);
  let resolve, reject;
  const p = new Promise((res, rej) => { resolve = res; reject = rej; });
  p.catch(() => {});
  jobs.set(key, p);
  const run = async () => {
    try {
      const seg = plan.segments[k];
      const paraEnd = k + 1 >= plan.segments.length || plan.segments[k + 1].p !== seg.p;
      const t0 = Date.now();
      const { opus, durationMs } = await tts.synthSegment(seg.text, { paraEnd });
      fs.mkdirSync(dirOf(plan), { recursive: true });
      const tmp = `${file}.part`;
      fs.writeFileSync(tmp, opus);
      fs.renameSync(tmp, file);
      if (k === 0 || process.env.TTS_STREAM_DEBUG === '1') {
        console.log(`TTS stream ${plan.id} seg ${k}/${plan.segments.length}: ${seg.text.length} chars → ${durationMs} ms of audio in ${Date.now() - t0} ms`);
      }
      resolve(file);
    } catch (e) {
      console.error(`TTS stream ${plan.id} seg ${k} failed: ${e.message}`);
      reject(e);
    } finally {
      jobs.delete(key);
    }
  };
  if (urgent) queue.unshift({ key, run }); else queue.push({ key, run });
  pump();
  return p;
}

/** Segment k's file, starting the ones after it too. */
function segment(plan, k) {
  const want = ensure(plan, k, true);
  for (let j = k + 1; j <= k + AHEAD && j < plan.segments.length; j++) ensure(plan, j, false);
  return want;
}

function sweep() {
  let dirs = [];
  try { dirs = fs.readdirSync(segRoot); } catch { return; }
  const now = Date.now();
  for (const d of dirs) {
    const full = path.join(segRoot, d);
    try {
      if (now - fs.statSync(full).mtimeMs > KEEP_MS) fs.rmSync(full, { recursive: true, force: true });
    } catch {}
  }
}

module.exports = { init, planFor, cachedPlan, segment, AHEAD };

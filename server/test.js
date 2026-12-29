#!/usr/bin/env node
/** End-to-end smoke test: boots the server on a random port and exercises every endpoint,
 * including accounts (signup/login/logout), per-user isolation, legacy-token adoption,
 * and the web UI. */
'use strict';

const { spawn } = require('child_process');
const fs = require('fs');
const http = require('http');
const path = require('path');
const os = require('os');
const zlib = require('zlib');
const assert = require('assert');

const PORT = 18090 + Math.floor(Math.random() * 1000);
const DATA_DIR = fs.mkdtempSync(path.join(os.tmpdir(), 'readlater-test-'));
const TOKEN = 'test-token-123'; // legacy token — adopted by the first account
const BASE = `http://127.0.0.1:${PORT}`;
const HEADERS = { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/json' };

async function api(method, p, body, headers = HEADERS) {
  const res = await fetch(BASE + p, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await res.text();
  let parsed;
  try { parsed = JSON.parse(text); } catch { parsed = text; }
  return { status: res.status, body: parsed };
}

/** POST an urlencoded form (as a browser would); no redirect following. */
async function form(p, fields, cookie) {
  const res = await fetch(BASE + p, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/x-www-form-urlencoded',
      ...(cookie ? { Cookie: cookie } : {}),
    },
    body: new URLSearchParams(fields).toString(),
    redirect: 'manual',
  });
  return res;
}

const cookieOf = (res) => (res.headers.get('set-cookie') || '').split(';')[0];

/** A minimal but structurally valid one-page PDF containing `text`. */
function makeTestPdf(text) {
  const stream = `BT /F1 12 Tf 72 720 Td (${text}) Tj ET`;
  const bodies = [
    '1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n',
    '2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n',
    '3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n',
    `4 0 obj\n<< /Length ${stream.length} >>\nstream\n${stream}\nendstream\nendobj\n`,
    '5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n',
  ];
  let out = '%PDF-1.4\n';
  const offsets = [];
  for (const b of bodies) { offsets.push(out.length); out += b; }
  const xrefPos = out.length;
  out += 'xref\n0 6\n0000000000 65535 f \n' +
    offsets.map((o) => String(o).padStart(10, '0') + ' 00000 n \n').join('');
  out += `trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n${xrefPos}\n%%EOF`;
  return Buffer.from(out, 'latin1');
}

/**
 * PalmDOC compression, greedy, for building test books: back-references
 * (3–10 bytes within 2047), space+char pairs, literal runs for high bytes and
 * plain bytes otherwise — every token the reader's decoder has to handle.
 */
function palmdocCompress(src) {
  const out = [];
  let i = 0;
  while (i < src.length) {
    let bestLen = 0, bestDist = 0;
    for (let d = 1; d <= Math.min(i, 2047); d++) {
      let l = 0;
      while (l < 10 && i + l < src.length && src[i + l - d] === src[i + l]) l++;
      if (l > bestLen) { bestLen = l; bestDist = d; }
    }
    if (bestLen >= 3) {
      const v = 0x8000 | (bestDist << 3) | (bestLen - 3);
      out.push(v >> 8, v & 0xff);
      i += bestLen;
    } else if (src[i] === 0x20 && i + 1 < src.length && src[i + 1] >= 0x40 && src[i + 1] <= 0x7f) {
      out.push(src[i + 1] ^ 0x80);
      i += 2;
    } else if (src[i] >= 0x80 || (src[i] >= 1 && src[i] <= 8)) {
      let n = 0;
      while (n < 8 && i + n < src.length && (src[i + n] >= 0x80 || (src[i + n] >= 1 && src[i + n] <= 8))) n++;
      out.push(n, ...src.subarray(i, i + n));
      i += n;
    } else {
      out.push(src[i++]);
    }
  }
  return Buffer.from(out);
}

/**
 * A MOBI 6 book as KindleGen/Calibre lay one out: PalmDB header and record
 * table; record 0 with the PalmDOC header, a MOBI header (UTF-8, extra-data
 * flags 0b11: multibyte overlap plus one size-prefixed trailing entry on every
 * text record) and EXTH title/author; then ~4 KB PalmDOC-compressed text
 * records. Built by hand so the test runs the actual container reader.
 */
function makeTestMobi({ title = 'The Mobi Book', author = 'M. Writer', chapters = 40, drm = false } = {}) {
  const html = '<html><head><guide></guide></head><body>'
    + '<h1>Chapter One</h1><p>The MOBI import pipeline extracted this sentence — with “curly quotes”.</p>'
    // a note reference, its note (as converted books set them), and an
    // ordinary superscript that is not a note
    + '<p>Area grew as r<sup>2</sup> did.<sup><small><a filepos=0000000123><u>1</u></a></small></sup> Then it stopped.</p>'
    + '<blockquote><sup><small><a filepos=0000000045><u>1</u></a></small></sup> Smith, A Citation Nobody Wants (1999), p. 4.</blockquote>'
    + Array.from({ length: chapters }, (_, i) =>
      `<mbp:pagebreak/><h2>Part ${i + 2}</h2><p width="0">Paragraph ${i} repeats words, repeats words, to compress well.</p>`).join('')
    + '<p>The very last line of the book.</p></body></html>';
  const text = Buffer.from(html, 'utf8');
  const RS = 4096;
  const textRecs = [];
  for (let o = 0; o < text.length; o += RS) {
    // Right after the text, the multibyte overlap (0 extra bytes, so one
    // byte with low bits 0); after it, a 3-byte trailing entry whose last
    // byte holds its size (0x83). Readers strip from the end inwards.
    textRecs.push(Buffer.concat([palmdocCompress(text.subarray(o, o + RS)), Buffer.from([0x00]), Buffer.from([0xaa, 0xbb, 0x83])]));
  }
  // EXTH: 100 author, 503 title
  const exthRec = (type, s) => { const d = Buffer.from(s, 'utf8'); const h = Buffer.alloc(8); h.writeUInt32BE(type, 0); h.writeUInt32BE(8 + d.length, 4); return Buffer.concat([h, d]); };
  const recs = [exthRec(100, author), exthRec(503, title)];
  let exth = Buffer.concat([Buffer.from('EXTH'), Buffer.alloc(8), ...recs]);
  exth.writeUInt32BE(exth.length, 4);
  exth.writeUInt32BE(recs.length, 8);
  exth = Buffer.concat([exth, Buffer.alloc((4 - (exth.length % 4)) % 4)]);
  const MOBI_LEN = 0xe8;
  const rec0 = Buffer.alloc(16 + MOBI_LEN);
  rec0.writeUInt16BE(2, 0);                 // PalmDOC compression
  rec0.writeUInt32BE(text.length, 4);
  rec0.writeUInt16BE(textRecs.length, 8);
  rec0.writeUInt16BE(RS, 10);
  rec0.writeUInt16BE(drm ? 2 : 0, 12);      // encryption
  rec0.write('MOBI', 16, 'latin1');
  rec0.writeUInt32BE(MOBI_LEN, 20);
  rec0.writeUInt32BE(2, 24);                // book
  rec0.writeUInt32BE(65001, 28);            // UTF-8
  rec0.writeUInt32BE(6, 36);                // MOBI 6
  rec0.writeUInt32BE(0x40, 0x80);           // EXTH present
  rec0.writeUInt16BE(0b11, 0xf2);           // extra data flags
  const nameAt = rec0.length + exth.length;
  const fullName = Buffer.from('Header Full Name', 'utf8');
  rec0.writeUInt32BE(nameAt, 0x54);
  rec0.writeUInt32BE(fullName.length, 0x58);
  const record0 = Buffer.concat([rec0, exth, fullName, Buffer.alloc(4)]);
  const records = [record0, ...textRecs];
  const header = Buffer.alloc(78 + records.length * 8 + 2);
  header.write('Mobi_Book_DB', 0, 'latin1');
  header.write('BOOKMOBI', 60, 'latin1');
  header.writeUInt16BE(records.length, 76);
  let off = header.length;
  records.forEach((r, i) => { header.writeUInt32BE(off, 78 + i * 8); off += r.length; });
  return Buffer.concat([header, ...records]);
}

/**
 * A real ZIP (deflate + one stored entry) laid out as a minimal EPUB 3. Built
 * by hand for the same reason makeTestPdf is: the test must exercise the actual
 * archive reader, and no ZIP writer ships with the server.
 *
 * The central directory deliberately carries an extra field the local headers
 * don't, which is legal and common — and which breaks any reader that computes
 * an entry's data offset from the wrong header.
 */
function makeTestEpub({ title = 'The Test Book', author = 'A. Writer' } = {}) {
  const CRC = new Int32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    CRC[i] = c;
  }
  const crc32 = (b) => {
    let c = -1;
    for (let i = 0; i < b.length; i++) c = CRC[(c ^ b[i]) & 0xff] ^ (c >>> 8);
    return (c ^ -1) >>> 0;
  };

  const chapter = (h, ps) => Buffer.from(`<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>${h}</title>
<style>p{color:red}</style><script>tracker()</script></head>
<body><h1>${h}</h1>
${ps.map((p) => `<p>${p}</p>`).join('\n')}
<blockquote><p>A quotation set inside a blockquote.</p></blockquote>
</body></html>`, 'utf8');

  const files = [
    { name: 'mimetype', data: Buffer.from('application/epub+zip', 'utf8'), store: true },
    { name: 'META-INF/container.xml', data: Buffer.from(`<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>`, 'utf8') },
    { name: 'OEBPS/content.opf', data: Buffer.from(`<?xml version="1.0"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>${title}</dc:title><dc:creator>${author}</dc:creator><dc:language>en</dc:language>
  </metadata>
  <manifest>
    <item id="cover" href="cover.jpg" media-type="image/jpeg"/>
    <item id="c0" href="ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="c1" href="ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="cover"/><itemref idref="c0"/><itemref idref="c1"/></spine>
</package>`, 'utf8') },
    { name: 'OEBPS/cover.jpg', data: Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]) },
    { name: 'OEBPS/ch1.xhtml', data: chapter('Chapter One', ['The EPUB import pipeline extracted this sentence.']) },
    { name: 'OEBPS/ch2.xhtml', data: chapter('Chapter Two', ['And this one came from the second chapter.<a epub:type="noteref" href="#n1">1</a> Onward.', '<aside epub:type="footnote" id="n1"><p>An EPUB footnote body.</p></aside>']) },
  ];

  const locals = [], central = [];
  let offset = 0;
  for (const f of files) {
    const body = f.store ? f.data : zlib.deflateRawSync(f.data);
    const name = Buffer.from(f.name, 'utf8');
    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4);
    lh.writeUInt16LE(f.store ? 0 : 8, 8);
    lh.writeUInt32LE(crc32(f.data), 14);
    lh.writeUInt32LE(body.length, 18); lh.writeUInt32LE(f.data.length, 22);
    lh.writeUInt16LE(name.length, 26); lh.writeUInt16LE(0, 28);
    locals.push(lh, name, body);

    const extra = Buffer.alloc(4); // present centrally, absent locally
    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6);
    ch.writeUInt16LE(f.store ? 0 : 8, 10);
    ch.writeUInt32LE(crc32(f.data), 16);
    ch.writeUInt32LE(body.length, 20); ch.writeUInt32LE(f.data.length, 24);
    ch.writeUInt16LE(name.length, 28); ch.writeUInt16LE(extra.length, 30);
    ch.writeUInt32LE(offset, 42);
    central.push(ch, name, extra);
    offset += lh.length + name.length + body.length;
  }
  const cd = Buffer.concat(central);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(files.length, 8); eocd.writeUInt16LE(files.length, 10);
  eocd.writeUInt32LE(cd.length, 12); eocd.writeUInt32LE(offset, 16);
  return Buffer.concat([Buffer.concat(locals), cd, eocd]);
}

/** Fake Anthropic Messages API: always "finds" a long article in the page. */
const LLM_HTML = '<p>' + 'This is the rescued article body, recovered by the language model from the raw page. '.repeat(12).trim() + '</p>';
function startMockAnthropic(port) {
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      // Photo highlights (photo.js): an image in, structured JSON out.
      let text = LLM_HTML;
      if (body.includes('"type":"image"')) {
        text = body.includes('cover, spine, title page')
          ? JSON.stringify({ title: 'The Photographed Book', author: 'A. Writer' })
          // an image of 0x01 bytes stands for an unmarked crop with paragraphs
          // cut off at its top and bottom edges
          : body.includes('AQEBAQEB')
            ? JSON.stringify({
              paragraphs: [
                { text: 'continued from the line above the crop.', complete: false },
                { text: 'A whole paragraph inside the crop.', complete: true },
                { text: 'Another whole one.', complete: true },
                { text: 'And one that runs past the bottom', complete: false },
              ],
              page: '43', marked: '',
            })
            : JSON.stringify({
              paragraphs: [
                { text: 'The first paragraph on the page.', complete: true },
                { text: 'A passage the reader underlined in pencil.', complete: true },
              ],
              page: '42', marked: 'A passage the reader underlined in pencil.',
            });
      }
      res.end(JSON.stringify({
        id: 'msg_mock', type: 'message', role: 'assistant', model: 'claude-haiku-4-5',
        content: [{ type: 'text', text }],
        stop_reason: 'end_turn', stop_sequence: null,
        usage: { input_tokens: 100, output_tokens: 100 },
      }));
    });
  });
  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => resolve(server)));
}

/** Fake OpenAI-compatible /audio/speech: returns a tiny valid WAV whose length
 *  scales with the input, so paragraph offsets come out strictly increasing. */
function startMockTts(port) {
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const input = (() => { try { return JSON.parse(body).input || ''; } catch { return ''; } })();
      const sampleRate = 24000;
      const samples = Math.max(2400, input.length * 240); // ~10ms/char
      const pcm = Buffer.alloc(samples * 2);
      const h = Buffer.alloc(44);
      h.write('RIFF', 0); h.writeUInt32LE(36 + pcm.length, 4); h.write('WAVE', 8);
      h.write('fmt ', 12); h.writeUInt32LE(16, 16); h.writeUInt16LE(1, 20); h.writeUInt16LE(1, 22);
      h.writeUInt32LE(sampleRate, 24); h.writeUInt32LE(sampleRate * 2, 28);
      h.writeUInt16LE(2, 32); h.writeUInt16LE(16, 34);
      h.write('data', 36); h.writeUInt32LE(pcm.length, 40);
      res.writeHead(200, { 'Content-Type': 'audio/wav' });
      res.end(Buffer.concat([h, pcm]));
    });
  });
  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => resolve(server)));
}

/** OpenAI-compatible /audio/transcriptions mock: any upload comes back as a
 *  fixed verbose_json transcript with a silence gap between segments 2 and 3,
 *  so paragraph splitting is observable. */
function startMockStt(port) {
  const server = http.createServer((req, res) => {
    req.resume(); // drain the multipart body; its contents don't matter
    req.on('end', () => {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        text: 'Welcome back to the show. Today we talk about timber towers. They sway, but they are safe.',
        duration: 16.0,
        segments: [
          { start: 0, end: 3, text: ' Welcome back to the show.' },
          { start: 3.2, end: 8, text: ' Today we talk about timber towers.' },
          { start: 12, end: 16, text: ' They sway, but they are safe.' },
        ],
      }));
    });
  });
  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => resolve(server)));
}

async function main() {
  const MOCK_LLM_PORT = PORT + 1;
  const mockLlm = await startMockAnthropic(MOCK_LLM_PORT);
  const MOCK_TTS_PORT = PORT + 2;
  const mockTts = await startMockTts(MOCK_TTS_PORT);
  const MOCK_STT_PORT = PORT + 4;
  const mockStt = await startMockStt(MOCK_STT_PORT);
  const MOCK_PAGE_PORT = PORT + 3;
  const mockPage = await new Promise((resolve) => {
    const s = http.createServer((req, res) => {
      res.writeHead(200, { 'Content-Type': 'text/html' });
      // A substantial article so Readability extracts it confidently and the
      // weak-parse LLM rescue does NOT fire — otherwise the mock LLM's canned
      // "rescued" text would asynchronously overwrite this, and the assertion
      // below would race that overwrite.
      res.end('<html><head><title>Shared Page Title</title>' +
        '<meta property="og:image" content="/thumb.jpg"></head><body><nav>menu</nav>' +
        '<article><p>The shared article body text goes here, and it continues for ' +
        'several sentences so that Readability treats it as a real article rather ' +
        'than a thin fragment. Newsletters and blog posts have paragraphs of prose, ' +
        'so the extractor needs a genuine body to lock onto. This paragraph exists ' +
        'to give it exactly that: enough words, in enough sentences, to clear the ' +
        'character threshold comfortably and settle on a single deterministic parse. ' +
        'No language-model rescue should be needed here, and none should run, because ' +
        'the readable text is already well past the weak-parse cutoff. We add a few ' +
        'more lines of ordinary prose to be safe, since the rescue trigger compares ' +
        'against a fixed character count and we want to clear it without any doubt. ' +
        'That keeps this test deterministic: Readability wins, the parse is stable, ' +
        'and the assertions below check the extracted article rather than a fleeting ' +
        'intermediate state that some slower or faster machine might race past.</p>' +
        '</article></body></html>');
    });
    s.listen(MOCK_PAGE_PORT, '127.0.0.1', () => resolve(s));
  });

  // pre-seed an old-format db (no users) to test legacy migration
  fs.writeFileSync(path.join(DATA_DIR, 'db.json'), JSON.stringify({
    articles: [{ id: 'orphan01', url: 'https://example.com/orphan', savedAt: 1000, archived: false, favorite: false, readParagraph: 0, title: 'Orphan Article', html: '<p>pre-account content</p>', updatedAt: 1000 }],
    highlights: [],
  }));

  const proc = spawn(process.execPath, [path.join(__dirname, 'server.js')], {
    env: {
      ...process.env, PORT: String(PORT), READLATER_DATA_DIR: DATA_DIR, READLATER_TOKEN: TOKEN,
      READLATER_INBOUND_SECRET: 'whsec-test', READLATER_INBOUND_DOMAIN: 'in.test',
      ANTHROPIC_API_KEY: 'sk-ant-test-not-real',
      ANTHROPIC_BASE_URL: `http://127.0.0.1:${MOCK_LLM_PORT}`,
      TTS_API_KEY: 'tts-test-not-real',
      TTS_API_URL: `http://127.0.0.1:${MOCK_TTS_PORT}`,
      TRANSCRIBE_API_URL: `http://127.0.0.1:${MOCK_STT_PORT}`,
    },
    stdio: ['ignore', 'pipe', 'inherit'],
  });

  // Wait for the server to come up. A cold start loads better-sqlite3's native
  // binding, pdf.js and linkedom, which on a slow/cold filesystem has taken
  // well over the 5s this used to allow — after which every assertion failed
  // with an ECONNREFUSED that looked like a broken server rather than one that
  // simply wasn't up yet. Wait longer, and say so plainly if it never arrives.
  let up = false;
  for (let i = 0; i < 300 && !up; i++) {
    try {
      const r = await fetch(BASE + '/login');
      up = r.ok;
    } catch { /* not up yet */ }
    if (!up) await new Promise((r) => setTimeout(r, 100));
  }
  if (!up) throw new Error(`test server never became ready on ${BASE} (30s)`);

  try {
    // ---- accounts -----------------------------------------------------
    // before any account exists: API token rejected, web redirects to login
    let r = await api('GET', '/api/articles');
    assert.strictEqual(r.status, 401, 'token useless before first signup');
    let res = await fetch(BASE + '/', { redirect: 'manual' });
    assert.strictEqual(res.status, 303, 'web root redirects when logged out');
    assert.strictEqual(res.headers.get('location'), '/login');

    // signup validation
    res = await form('/signup', { username: 'al', password: 'longenough1' });
    assert.strictEqual(res.status, 400, 'short username rejected');
    res = await form('/signup', { username: 'alice', password: 'short' });
    assert.strictEqual(res.status, 400, 'short password rejected');

    // first account adopts the legacy token + orphaned articles
    res = await form('/signup', { username: 'alice', password: 'correct-horse' });
    assert.strictEqual(res.status, 303, 'signup redirects to /');
    const aliceCookie = cookieOf(res);
    assert.ok(aliceCookie.startsWith('rl_sid='), 'session cookie set');

    r = await api('GET', '/api/me');
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.username, 'alice');
    assert.strictEqual(r.body.token, TOKEN, 'first account adopts legacy token');

    r = await api('GET', '/api/articles');
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.articles.length, 1, 'orphan article adopted');
    assert.strictEqual(r.body.articles[0].title, 'Orphan Article');

    // duplicate username rejected
    res = await form('/signup', { username: 'ALICE', password: 'whatever123' });
    assert.strictEqual(res.status, 400, 'duplicate username rejected (case-insensitive)');

    // login: wrong password fails, right password sets a session
    res = await form('/login', { username: 'alice', password: 'wrong-password' });
    assert.strictEqual(res.status, 401);
    res = await form('/login', { username: 'alice', password: 'correct-horse' });
    assert.strictEqual(res.status, 303);

    // ---- article API (as alice, via bearer token) ----------------------
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/story',
      title: 'A Great Story',
      byline: 'Jane Writer',
      siteName: 'Example News',
      excerpt: 'The first lines of a great story...',
      html: '<h2>Chapter 1</h2><p>It was a dark and stormy night.</p><p>Then it got worse.</p>',
      textContent: 'Chapter 1 It was a dark and stormy night. Then it got worse.',
    });
    assert.strictEqual(r.status, 201);
    const articleId = r.body.id;
    assert.ok(articleId, 'article gets an id');
    assert.strictEqual(r.body.userId, undefined, 'userId not leaked in responses');

    // re-saving same URL updates, not duplicates
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/story',
      title: 'A Great Story (updated)',
      html: '<p>Updated content.</p>',
    });
    assert.strictEqual(r.body.id, articleId, 're-save dedupes by url');

    // validation
    r = await api('POST', '/api/articles', { title: 'no url or html' });
    assert.strictEqual(r.status, 400);

    // ---- "From phone": articles saved via the Android share sheet are listed
    // on the web until the same URL is saved again from Firefox.
    const webGet = async (p, cookie) => {
      const wr = await fetch(BASE + p, { headers: { Cookie: cookie }, redirect: 'manual' });
      return { status: wr.status, html: await wr.text(), setCookie: wr.headers.get('set-cookie') || '' };
    };
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/from-phone', title: 'Shared From The Phone',
      html: '<p>Server-fetched version.</p>', source: 'android-share',
    });
    assert.strictEqual(r.status, 201);
    assert.strictEqual(r.body.source, 'android-share');
    const phoneId = r.body.id;
    let w = await webGet('/?src=phone', aliceCookie);
    assert.strictEqual(w.status, 200);
    assert.ok(w.html.includes('Shared From The Phone'), 'phone-saved article listed under From phone');
    assert.ok(!w.html.includes('A Great Story'), 'browser-saved article not in the phone list');
    assert.ok(w.html.includes('href="https://example.com/from-phone" target="_blank"'), 'row links straight to the original');
    assert.ok(w.html.includes('saved from phone'), 'row is tagged with its source');
    r = await api('GET', '/api/views');
    // the saved-view API accepts the same restriction
    r = await api('POST', '/api/views', { name: 'Phone', filters: { sources: ['android-share'], includeArchived: true } });
    assert.strictEqual(r.status, 201);
    assert.deepStrictEqual(r.body.filters.sources, ['android-share']);
    w = await webGet(`/?view=v:${r.body.id}`, aliceCookie);
    assert.ok(w.html.includes('Shared From The Phone') && !w.html.includes('A Great Story'), 'saved view filters by source');
    await api('DELETE', `/api/views/${r.body.id}`);
    // automatic re-save from the extension: the candidate list, and the guards
    r = await api('GET', '/api/resave-candidates');
    assert.ok(r.body.articles.some((x) => x.id === phoneId && x.url === 'https://example.com/from-phone'),
      'a phone save is a re-save candidate');
    const fullText = 'A complete server-fetched article paragraph with plenty of words in it. '.repeat(40);
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-good', title: 'Good Phone Copy',
      html: `<p>${fullText}</p>`, textContent: fullText, source: 'android-share',
    });
    const goodId = r.body.id;
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-good', title: 'Consent wall', html: '<p>Accept cookies to continue.</p>',
      textContent: 'Accept cookies to continue.', source: 'browser-page', autoResave: true,
    });
    assert.strictEqual(r.body.skipped, 'capture is shorter', 'a thinner capture never replaces a good copy');
    r = await api('GET', `/api/articles/${goodId}`);
    assert.ok(r.body.html.includes('server-fetched article') && r.body.source === 'android-share', 'good copy untouched');

    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-hl', title: 'Highlighted', html: '<p>Subscribe to read.</p>', source: 'android-share',
    });
    const phoneHlId = r.body.id;
    await api('POST', '/api/highlights', { url: 'https://example.com/phone-hl', text: 'Subscribe to read.' });
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-hl', title: 'Highlighted', html: `<p>${fullText}</p>`,
      textContent: fullText, source: 'browser-page', autoResave: true,
    });
    assert.strictEqual(r.body.skipped, 'has highlights', 'highlighted articles keep the copy they were made on');

    r = await api('POST', '/api/articles', { url: 'https://example.com/never-saved', title: 'X', html: '<p>x</p>', autoResave: true });
    assert.strictEqual(r.body.skipped, 'not saved', 'an automatic re-save never creates an article');

    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-teaser', title: 'Teaser', html: '<p>Subscribe to read.</p>', source: 'android-share',
    });
    const teaserId = r.body.id;
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-teaser', title: 'The Whole Story', html: `<p>${fullText}</p>`,
      textContent: fullText, source: 'browser-page', autoResave: true,
    });
    assert.strictEqual(r.body.id, teaserId, 'teaser replaced in place');
    assert.strictEqual(r.body.source, 'browser-page', 'and no longer a phone save');
    assert.ok(r.body.html.includes('server-fetched article'), 'with the captured page');
    r = await api('GET', '/api/resave-candidates');
    assert.ok(!r.body.articles.some((x) => x.id === teaserId), 'a re-saved article leaves the candidate list');
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/phone-teaser', title: 'Again', html: `<p>${fullText}</p>`,
      textContent: fullText, source: 'browser-page', autoResave: true,
    });
    assert.strictEqual(r.body.skipped, 'already re-saved', 'a second automatic capture is a no-op');
    for (const id of [goodId, phoneHlId, teaserId]) await api('DELETE', `/api/articles/${id}`);

    // re-saving from the Firefox extension flips the source, so it drops off the list
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/from-phone', title: 'Shared From The Phone',
      html: '<p>Rendered-in-Firefox version.</p>', source: 'browser-page',
    });
    assert.strictEqual(r.body.id, phoneId, 'same article');
    assert.strictEqual(r.body.source, 'browser-page', 'source follows the latest full-page capture');
    w = await webGet('/?src=phone', aliceCookie);
    assert.ok(!w.html.includes('Shared From The Phone'), 'gone from the phone list after a Firefox re-save');
    assert.ok(w.html.includes('Nothing saved from the phone'), 'empty-state copy for the phone list');

    // ---- sticky sort: picking Random keeps its order (the seed) across visits
    // until another sort is picked or the list is explicitly reshuffled.
    w = await webGet('/?sort=random', aliceCookie);
    let m = w.setCookie.match(/rl_sort=random:([a-z0-9]+)/);
    assert.ok(m, 'choosing Random stores its seed');
    const seed1 = m[1];
    w = await webGet('/', aliceCookie + '; rl_sort=random:' + seed1);
    assert.ok(w.html.includes('<option value="random" selected>'), 'plain / keeps the random sort');
    // the seed rides in each row's ?from= back-link (URL-encoded), which is the only place it shows without a pager
    assert.ok(w.html.includes('seed%3D' + seed1), 'and the same seed (same order)');
    assert.strictEqual(w.setCookie.includes('rl_sort='), false, 'nothing to re-store');
    w = await webGet('/?sort=random', aliceCookie + '; rl_sort=random:' + seed1);
    assert.ok(w.html.includes('seed%3D' + seed1), 're-submitting the dropdown on Random does not reshuffle');
    w = await webGet('/?sort=random&seed=abcd1234', aliceCookie + '; rl_sort=random:' + seed1);
    assert.ok(w.setCookie.includes('rl_sort=random:abcd1234'), 'Shuffle (a new seed) replaces the stored order');
    w = await webGet('/?sort=newest', aliceCookie + '; rl_sort=random:' + seed1);
    assert.ok(w.setCookie.includes('rl_sort=newest'), 'picking another sort ends the random order');
    w = await webGet('/highlights?sort=random', aliceCookie);
    m = w.setCookie.match(/rl_hlsort=random:([a-z0-9]+)/);
    assert.ok(m, 'random highlights store a seed too');
    w = await webGet('/highlights?sort=random', aliceCookie + '; rl_hlsort=random:' + m[1]);
    // (no highlighted rows yet, so no back-links to read the seed out of; the
    // stored one being accepted shows as nothing to re-store)
    assert.strictEqual(w.setCookie.includes('rl_hlsort='), false, 'random highlights keep their seed');
    // leave the account as the tests below expect it
    r = await api('DELETE', `/api/articles/${phoneId}`);
    assert.strictEqual(r.status, 200);

    // list (metadata only, no html)
    r = await api('GET', '/api/articles');
    assert.strictEqual(r.body.articles.length, 2);
    assert.strictEqual(r.body.articles[0].title, 'A Great Story (updated)');
    assert.strictEqual(r.body.articles[0].html, undefined, 'list omits html');

    // fetch full article
    r = await api('GET', `/api/articles/${articleId}`);
    assert.strictEqual(r.body.html, '<p>Updated content.</p>');

    // patch state (as the app does) — scroll and TTS positions are separate
    r = await api('PATCH', `/api/articles/${articleId}`, { favorite: true, readParagraph: 3 });
    assert.strictEqual(r.body.favorite, true);
    assert.strictEqual(r.body.readParagraph, 3);
    r = await api('PATCH', `/api/articles/${articleId}`, { ttsParagraph: 7 });
    assert.strictEqual(r.body.ttsParagraph, 7);
    assert.strictEqual(r.body.readParagraph, 3, 'ttsParagraph patch leaves readParagraph alone');

    // archive filtering
    await api('PATCH', `/api/articles/${articleId}`, { archived: true });
    r = await api('GET', '/api/articles');
    assert.strictEqual(r.body.articles.length, 1, 'archived hidden by default');
    r = await api('GET', '/api/articles?includeArchived=1');
    assert.strictEqual(r.body.articles.length, 2);

    // highlights
    r = await api('POST', `/api/articles/${articleId}/highlights`, {
      text: 'It was a dark and stormy night.',
      note: 'classic opener',
      paragraphIndex: 1,
      clientId: 'client-uuid-1',
    });
    assert.strictEqual(r.status, 201);
    const hlId = r.body.id;

    // idempotent re-post by clientId
    r = await api('POST', `/api/articles/${articleId}/highlights`, {
      text: 'It was a dark and stormy night.',
      clientId: 'client-uuid-1',
    });
    assert.strictEqual(r.body.id, hlId, 'clientId dedupes');

    r = await api('GET', `/api/articles/${articleId}/highlights`);
    assert.strictEqual(r.body.highlights.length, 1);

    r = await api('GET', '/api/highlights');
    assert.strictEqual(r.body.highlights[0].articleTitle, 'A Great Story (updated)');

    const md = await fetch(BASE + '/api/highlights/export.md', { headers: HEADERS });
    const mdText = await md.text();
    assert.ok(mdText.includes('> It was a dark and stormy night.'), 'markdown export contains quote');

    // ---- second account is isolated ------------------------------------
    res = await form('/signup', { username: 'bob', password: 'bobs-password' });
    assert.strictEqual(res.status, 303);
    const bobCookie = cookieOf(res);
    r = await api('GET', '/api/me', undefined, { Cookie: bobCookie });
    const bobToken = r.body.token;
    assert.ok(bobToken && bobToken !== TOKEN, 'second account gets its own token');
    const BOB = { Authorization: `Bearer ${bobToken}`, 'Content-Type': 'application/json' };

    r = await api('GET', '/api/articles?includeArchived=1', undefined, BOB);
    assert.strictEqual(r.body.articles.length, 0, "bob can't see alice's articles");
    r = await api('GET', `/api/articles/${articleId}`, undefined, BOB);
    assert.strictEqual(r.status, 404, "bob can't fetch alice's article by id");
    r = await api('DELETE', `/api/highlights/${hlId}`, undefined, BOB);
    assert.strictEqual(r.status, 404, "bob can't delete alice's highlight");
    r = await api('GET', '/api/health', undefined, BOB);
    assert.strictEqual(r.body.articles, 0, 'health counts are per-user');

    // ---- web UI ---------------------------------------------------------
    res = await fetch(BASE + '/', { headers: { Cookie: aliceCookie } });
    assert.strictEqual(res.status, 200);
    let html = await res.text();
    assert.ok(html.includes('A Great Story (updated)') === false, 'archived article not in inbox');
    assert.ok(html.includes('Orphan Article'), 'inbox lists article');
    assert.ok(res.headers.get('content-security-policy').includes("script-src 'nonce-"), 'CSP present');

    res = await fetch(BASE + `/?view=archive`, { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('A Great Story (updated)'), 'archive view lists archived article');

    res = await fetch(BASE + `/read/${articleId}`, { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('<p>Updated content.</p>'), 'reader renders stored html');
    assert.ok(html.includes('It was a dark and stormy night.'), 'reader shows highlights');

    res = await fetch(BASE + `/read/${articleId}`, { headers: { Cookie: bobCookie } });
    assert.strictEqual(res.status, 404, "bob can't read alice's article in the web UI");

    // highlights page groups by article with counts
    res = await fetch(BASE + '/highlights', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('1 highlight'), 'highlights page shows per-article count');
    assert.ok(html.includes(`/read/${articleId}`), 'highlights page links to the article');

    // min/max highlights per article (this article has 1), under any sort
    const hlHtml = async (qs) => (await fetch(BASE + '/highlights?' + qs, { headers: { Cookie: aliceCookie } })).text();
    for (const [qs, shown] of [['min=1&max=1', true], ['min=2', false], ['max=1', true], ['min=3&max=1', true],
      ['sort=random&min=1', true], ['sort=random&min=2', false], ['min=&max=', true], ['min=junk', true]]) {
      assert.strictEqual((await hlHtml(qs)).includes(`/read/${articleId}`), shown, `highlights range ${qs}`);
    }
    assert.ok(/href="[^"]*min=1&(amp;)?max=4[^"]*seed=[^"]*" title="Reshuffle"/.test(await hlHtml('sort=random&min=1&max=4')), 'Shuffle keeps the range');

    // topics page: the form and coverage line render (search itself is covered
    // by testTopics; this server's mock LLM only speaks HTML)
    res = await fetch(BASE + '/topics', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.strictEqual(res.status, 200);
    assert.ok(html.includes('class="search topic-search"') && html.includes('highlighted articles'), 'topics page renders its search form');
    res = await fetch(BASE + '/topics?q=history', { headers: { Cookie: aliceCookie } });
    assert.strictEqual(res.status, 200, 'a topic search with no cards yet still renders');

    res = await fetch(BASE + '/settings', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes(TOKEN), 'settings shows the API token');

    // ---- public share link -----------------------------------------------
    r = await api('GET', `/api/articles/${articleId}/share`);
    assert.strictEqual(r.body.shareId, null, 'articles start unshared');
    r = await api('POST', `/api/articles/${articleId}/share`);
    assert.strictEqual(r.status, 201);
    const shareId = r.body.shareId;
    assert.ok(shareId && shareId.length >= 20, 'share slug is long enough not to be guessed');
    assert.strictEqual(r.body.url, `${BASE}/p/${shareId}`, 'share url built from the request origin');
    r = await api('POST', `/api/articles/${articleId}/share`);
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.shareId, shareId, 'sharing twice keeps the link already handed out');

    // the whole point: no session, no cookie, still readable
    res = await fetch(BASE + `/p/${shareId}`);
    assert.strictEqual(res.status, 200, 'shared article readable without logging in');
    html = await res.text();
    assert.ok(html.includes('<p>Updated content.</p>'), 'public page renders the parsed article');
    assert.ok(html.includes('A Great Story (updated)'), 'public page shows the title');
    assert.ok(!html.includes('It was a dark and stormy night.'), 'public page hides highlights');
    assert.ok(!html.includes('classic opener'), 'public page hides highlight notes');
    assert.ok(!html.includes('alice'), 'public page does not name the owner');
    assert.ok(!html.includes('/highlights'), 'public page has no nav into the library');
    assert.ok(!html.includes('/read/'), 'public page does not link to the private reader');
    assert.ok(html.includes('noindex'), 'public page asks not to be indexed');
    assert.strictEqual(res.headers.get('x-robots-tag'), 'noindex, nofollow');

    // owner-facing surfaces show that it is shared
    res = await fetch(BASE + `/read/${articleId}`, { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('Shared ✓'), 'reader shows the article is shared');
    res = await fetch(BASE + '/?view=archive', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('shared'), 'article list marks shared articles');

    // only the owner can publish or revoke
    r = await api('POST', `/api/articles/${articleId}/share`, undefined, BOB);
    assert.strictEqual(r.status, 404, "bob can't share alice's article");
    r = await api('DELETE', `/api/articles/${articleId}/share`, undefined, BOB);
    assert.strictEqual(r.status, 404, "bob can't revoke alice's share");
    res = await fetch(BASE + `/p/${shareId}`, { headers: { Cookie: bobCookie } });
    assert.strictEqual(res.status, 200, 'a share link works for any visitor, logged in or not');

    // revoking breaks every copy of the link, and re-sharing mints a new one
    r = await api('DELETE', `/api/articles/${articleId}/share`);
    assert.strictEqual(r.status, 200);
    res = await fetch(BASE + `/p/${shareId}`);
    assert.strictEqual(res.status, 404, 'revoked link stops working');
    r = await api('POST', `/api/articles/${articleId}/share`);
    assert.notStrictEqual(r.body.shareId, shareId, 're-sharing does not resurrect the old link');
    const shareId2 = r.body.shareId;

    res = await fetch(BASE + '/p/not-a-real-slug');
    assert.strictEqual(res.status, 404, 'unknown slug is a 404, not a peek at someone else');

    // deleting the article takes the public link with it
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/ephemeral', title: 'Ephemeral', html: '<p>Here briefly.</p>',
    });
    const ephemeralId = r.body.id;
    r = await api('POST', `/api/articles/${ephemeralId}/share`);
    const ephemeralShare = r.body.shareId;
    res = await fetch(BASE + `/p/${ephemeralShare}`);
    assert.strictEqual(res.status, 200);
    await api('DELETE', `/api/articles/${ephemeralId}`);
    res = await fetch(BASE + `/p/${ephemeralShare}`);
    assert.strictEqual(res.status, 404, 'deleting the article kills its share link');

    await api('DELETE', `/api/articles/${articleId}/share`); // leave it unshared for later assertions
    assert.ok(shareId2, 'second slug was issued');

    // ---- archiving from the web UI ----------------------------------------
    // The list's Archive button PATCHes then re-renders. With no cache
    // directive the browser was free to answer that reload from cache, leaving
    // the archived article on screen — indistinguishable from a dead button.
    res = await fetch(BASE + '/', { headers: { Cookie: aliceCookie } });
    assert.strictEqual(res.headers.get('cache-control'), 'no-store',
      'per-account pages must not be cached');
    html = await res.text();
    assert.ok(html.includes('const VIEW = "inbox"'), 'list tells its script which view it is');
    assert.ok(html.includes('if (!res.ok)'), 'list surfaces a failed archive instead of reloading over it');

    res = await fetch(BASE + `/read/${articleId}?from=%2F`, { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.strictEqual((html.match(/data-act="archive"/g) || []).length, 3,
      'reader offers Archive at the top, in the floating bar, and at the end of the article');
    assert.ok(html.includes('id="float-bar"') && html.includes('id="fs-btn"'),
      'reader has the scroll-up floating bar and a full-screen toggle');
    assert.ok(html.includes('end-actions'), 'reader has an end-of-article action bar');
    // Reading on the web has to move the phone's resume point (TtsService
    // falls back to readParagraph), so the reader counts blocks as the app does
    // and PATCHes the position — but only after the reader has moved.
    assert.ok(/const READ_AT = \d+;/.test(html), 'reader knows the saved reading position');
    assert.ok(/const ARCHIVED = (true|false);/.test(html), 'reader knows if it is archived (those open at the top)');
    assert.ok(html.includes('const BLOCKS =') && html.includes('readParagraph: block'),
      'reader saves its position in app block numbering');
    assert.ok(html.indexOf('const BLOCKS =') < html.indexOf('for (const h of HLS) anchorHighlight(h)'),
      'blocks are counted before highlight marks are inserted');

    // Add to Home Screen is the only way to lose the toolbars in iPad Firefox.
    assert.ok(html.includes('rel="manifest"') && html.includes('apple-mobile-web-app-capable'),
      'pages link the web app manifest and opt into standalone launch');
    assert.ok(/manifest-src 'self'/.test(res.headers.get('content-security-policy')), 'CSP allows the manifest');
    res = await fetch(BASE + '/manifest.webmanifest'); // no cookie: iOS fetches it signed out
    assert.strictEqual(res.status, 200);
    assert.strictEqual((await res.json()).display, 'fullscreen');
    res = await fetch(BASE + '/icon-180.png');
    assert.strictEqual(res.headers.get('content-type'), 'image/png');
    assert.ok(Buffer.from(await res.arrayBuffer()).subarray(1, 4).toString() === 'PNG', 'touch icon is a real PNG');
    // the button's data-act is a verb; the PATCH body must use the API's field
    assert.ok(!/JSON\.stringify\(\{ \[act\]: (on|val) \}\)/.test(html),
      'archive buttons send `archived`, not the raw data-act verb');
    // (Outside a book AFTER_ARCHIVE is the back target; in one, the next chapter.)
    assert.ok(html.includes('location.href = AFTER_ARCHIVE'), 'archiving leaves the article');
    assert.ok(/const BACK_TO = ("[^"]*");\s[\s\S]*const AFTER_ARCHIVE = \1;/.test(html),
      'archiving returns to the list you came from');

    // reading-type controls, applied before first paint
    assert.ok(html.includes('id="type-btn"'), 'reader has the Aa button');
    assert.ok(html.includes('id="type-dialog"'), 'reader has the type panel');
    assert.ok(/<body class="reading">/.test(html), 'reader body carries the reading class');
    for (const ctl of ['type-family', 'type-size', 'type-lead', 'type-width']) {
      assert.ok(html.includes(`id="${ctl}"`), `type panel has ${ctl}`);
    }
    assert.ok(html.indexOf('window.__type') < html.indexOf('<body'),
      'type settings are applied in <head>, before the article paints');
    assert.ok(html.includes('blockAt(') && html.includes("addEventListener('touchend'"),
      'double-tap-to-highlight is wired up');

    // the public page gets none of it: no scripts, no controls, still no-store
    r = await api('POST', `/api/articles/${articleId}/share`);
    const uiShare = r.body.shareId;
    res = await fetch(BASE + `/p/${uiShare}`);
    assert.strictEqual(res.headers.get('cache-control'), 'no-store',
      'revoking a share must not be defeated by a cached copy');
    html = await res.text();
    assert.ok(!html.includes('<script'), 'public page runs no script at all');
    assert.ok(!html.includes('data-act='), 'public page has no article actions');
    assert.ok(!html.includes('<div class="end-actions">'), 'public page has no archive bar');
    await api('DELETE', `/api/articles/${articleId}/share`);

    // ---- search: article-state filter + header quick search ----------------
    // Three articles matching one word, in three different states.
    const mkState = async (slug, title) => (await api('POST', '/api/articles', {
      url: `https://example.com/${slug}`, title, html: '<p>A kestrel hovers over the verge.</p>',
    })).body.id;
    const kInbox = await mkState('kestrel-1', 'Kestrel Inbox');
    const kArch = await mkState('kestrel-2', 'Kestrel Archived');
    const kFav = await mkState('kestrel-3', 'Kestrel Favorite');
    await api('PATCH', `/api/articles/${kArch}`, { archived: true });
    await api('PATCH', `/api/articles/${kFav}`, { favorite: true });
    // A typed search defaults to highlighted articles, so the three above get
    // one each; a fourth, unhighlighted, shows the default and the way out.
    for (const id of [kInbox, kArch, kFav]) {
      await api('POST', `/api/articles/${id}/highlights`, { text: 'A kestrel hovers', paragraphIndex: 0 });
    }
    const kPlain = await mkState('kestrel-4', 'Kestrel Plain');
    // "Delete all" on one article clears its highlights and leaves others'.
    // kPlain ends up unhighlighted again, which the searches below rely on.
    await api('POST', `/api/articles/${kPlain}/highlights`, { text: 'A kestrel hovers', paragraphIndex: 0 });
    await api('POST', `/api/articles/${kPlain}/highlights`, { text: 'Then it stoops', paragraphIndex: 0 });
    let delAll = await api('DELETE', `/api/articles/${kPlain}/highlights`);
    assert.strictEqual(delAll.body.deleted, 2, 'delete all removes every highlight on the article');
    delAll = await api('GET', `/api/articles/${kPlain}/highlights`);
    assert.strictEqual(delAll.body.highlights.length, 0);
    delAll = await api('GET', `/api/articles/${kInbox}/highlights`);
    assert.strictEqual(delAll.body.highlights.length, 1, "other articles' highlights untouched");

    const kHits = async (qs) => {
      const page = await fetch(BASE + qs, { headers: { Cookie: aliceCookie } });
      const h = await page.text();
      return ['Kestrel Inbox', 'Kestrel Archived', 'Kestrel Favorite', 'Kestrel Plain'].filter((t) => h.includes('>' + t + '<'));
    };
    assert.ok(!(await kHits('/?q=kestrel')).includes('Kestrel Plain'), 'a typed search defaults to highlighted articles');
    assert.ok((await kHits('/?q=kestrel&hl=any')).includes('Kestrel Plain'), 'hl=any searches every article');
    assert.ok((await kHits('/?state=inbox')).includes('Kestrel Plain'), 'no words typed, no highlights default');
    res = await fetch(BASE + '/?q=kestrel', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('· with highlights'), 'the result line says it is limited to highlights');
    assert.ok(html.includes('hl=any'), 'and links to searching all articles');
    res = await fetch(BASE + '/?q=kestrel&hl=any&sort=random', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('value="any" selected'), '"Highlights: any" stays chosen');
    assert.ok(html.includes('name="hl" value="any"'), 'save-as-view keeps "any" rather than the default');
    assert.ok(html.includes('hl=any'), 'pager/shuffle links keep "any"');
    // Default stays "anywhere": a search you typed should reach the archive.
    assert.deepStrictEqual((await kHits('/?q=kestrel')).sort(),
      ['Kestrel Archived', 'Kestrel Favorite', 'Kestrel Inbox'], 'search spans every state by default');
    assert.deepStrictEqual((await kHits('/?q=kestrel&state=inbox')).sort(),
      ['Kestrel Favorite', 'Kestrel Inbox'], 'inbox-only drops the archived one');
    assert.deepStrictEqual(await kHits('/?q=kestrel&state=archived'),
      ['Kestrel Archived'], 'archived-only keeps just the archived one');
    assert.deepStrictEqual(await kHits('/?q=kestrel&state=favorites'),
      ['Kestrel Favorite'], 'favorites-only keeps just the starred one');
    // A state on its own is a query — no words needed.
    assert.deepStrictEqual(await kHits('/?state=archived'),
      ['Kestrel Archived'], 'state alone filters the list');
    assert.deepStrictEqual(await kHits('/?q=kestrel&state=nonsense').then((r) => r.sort()),
      ['Kestrel Archived', 'Kestrel Favorite', 'Kestrel Inbox'], 'an unknown state falls back to anywhere');

    res = await fetch(BASE + '/?q=kestrel&state=inbox', { headers: { Cookie: aliceCookie } });
    html = await res.text();
    assert.ok(html.includes('<select name="state"'), 'state dropdown is on the search form');
    assert.ok(html.includes('value="inbox" selected'), 'the chosen state stays chosen');
    assert.ok(html.includes('· inbox only'), 'the result count says the search was narrowed');
    assert.ok(html.includes('name="state" value="inbox"'), 'save-as-view carries the state');
    // Links built by buildQs (pager, shuffle) must keep the state, and drop it when 'any'.
    res = await fetch(BASE + '/?q=kestrel&state=inbox&sort=random', { headers: { Cookie: aliceCookie } });
    assert.ok((await res.text()).includes('state=inbox&sort=random'), 'pager/shuffle links keep the state');
    res = await fetch(BASE + '/?q=kestrel&sort=random', { headers: { Cookie: aliceCookie } });
    assert.ok(!(await res.text()).includes('state='), "the default state isn't dragged through URLs");

    // The quick-search box rides in the header on every signed-in page.
    for (const p of ['/', '/highlights', '/settings', `/read/${kInbox}`]) {
      res = await fetch(BASE + p, { headers: { Cookie: aliceCookie } });
      assert.ok((await res.text()).includes('<form class="hdr-search"'), `header search present on ${p}`);
    }
    res = await fetch(BASE + '/login');
    assert.ok(!(await res.text()).includes('<form class="hdr-search"'), 'no header search when logged out');
    res = await fetch(BASE + '/?q=kestrel', { headers: { Cookie: aliceCookie } });
    assert.ok(/class="hdr-search"[\s\S]{0,240}value="kestrel"/.test(await res.text()),
      'header box shows the current article search');
    res = await fetch(BASE + '/highlights?q=kestrel', { headers: { Cookie: aliceCookie } });
    assert.ok(!/class="hdr-search"[\s\S]{0,240}value="kestrel"/.test(await res.text()),
      "the highlights page's own q is not echoed into the article-search box");

    for (const id of [kInbox, kArch, kFav, kPlain]) await api('DELETE', `/api/articles/${id}`);

    // ---- reader script can't be closed early by article data ---------------
    // JSON.stringify leaves '<' alone, so a value containing "</script>" used to
    // end the inline script tag and take the whole reader's JS with it. Hostile
    // pages control the URL (via og:url), so this is not only self-inflicted.
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/</script><b>x</b>',
      title: 'Breakout </script> attempt',
      html: '<p>Body.</p>',
    });
    const breakoutId = r.body.id;
    await api('POST', `/api/articles/${breakoutId}/highlights`, { text: 'quote with </script> inside' });
    res = await fetch(BASE + `/read/${breakoutId}`, { headers: { Cookie: aliceCookie } });
    html = await res.text();
    // Every closing tag must be matched by one the server opened; an extra one
    // means article data escaped into the markup.
    assert.strictEqual(
      (html.match(/<\/script>/g) || []).length,
      (html.match(/<script\b/g) || []).length,
      'article data cannot close the reader\'s script tag early');
    assert.ok(html.includes('\\u003c/script>'), 'the dangerous sequence is escaped, not dropped');
    await api('DELETE', `/api/articles/${breakoutId}`);

    // session cookie works on /api (used by the web UI's buttons)
    r = await api('PATCH', `/api/articles/${articleId}`, { archived: false }, { Cookie: aliceCookie, 'Content-Type': 'application/json' });
    assert.strictEqual(r.status, 200);

    // logout kills the session
    res = await form('/logout', {}, aliceCookie);
    assert.strictEqual(res.status, 303);
    res = await fetch(BASE + '/', { headers: { Cookie: aliceCookie }, redirect: 'manual' });
    assert.strictEqual(res.status, 303, 'session destroyed after logout');

    // ---- token exchange (device login) -----------------------------------
    r = await api('POST', '/api/login', { username: 'alice', password: 'correct-horse' }, { 'Content-Type': 'application/json' });
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.token, TOKEN, 'login returns the API token');
    assert.strictEqual(r.body.username, 'alice');
    r = await api('POST', '/api/login', { username: 'alice', password: 'nope-nope-nope' }, { 'Content-Type': 'application/json' });
    assert.strictEqual(r.status, 401, 'wrong password rejected');
    r = await api('POST', '/api/login', { username: 'ghost', password: 'whatever123' }, { 'Content-Type': 'application/json' });
    assert.strictEqual(r.status, 401, 'unknown user rejected');

    // ---- search & filters -----------------------------------------------
    const aliceCookie2 = cookieOf(await form('/login', { username: 'alice', password: 'correct-horse' }));
    await api('PATCH', `/api/articles/${articleId}`, { archived: true }); // was unarchived by the web UI test
    await api('POST', '/api/articles', {
      url: 'https://blog.rust-lang.org/some-post',
      title: 'Ownership Explained',
      html: '<p>The borrow checker enforces aliasing rules.</p>',
      textContent: 'The borrow checker enforces aliasing rules.',
    });
    // q matches body text, multi-term is AND
    r = await api('GET', '/api/articles?q=borrow+checker');
    assert.strictEqual(r.body.articles.length, 1, 'search matches textContent');
    assert.strictEqual(r.body.articles[0].title, 'Ownership Explained');
    assert.strictEqual(r.body.articles[0].wordCount, 6, 'list metadata carries wordCount');

    // wordCount ignores script/style content (would otherwise inflate reading time)
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/scripted',
      title: 'ScriptedWord',
      html: '<script type="application/ld+json">{"a":"' + 'x '.repeat(500) + '"}</script>' +
        '<p>Just five real words here.</p>',
    });
    assert.ok(r.body.wordCount < 20, `script content excluded from wordCount (got ${r.body.wordCount})`);
    await api('DELETE', `/api/articles/${r.body.id}`);
    r = await api('GET', '/api/articles?q=borrow+zebra');
    assert.strictEqual(r.body.articles.length, 0, 'all terms must match');
    // q matches archived only with includeArchived
    r = await api('GET', '/api/articles?q=great+story');
    assert.strictEqual(r.body.articles.length, 0, 'archived excluded by default');
    r = await api('GET', '/api/articles?q=great+story&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 1, 'archived searchable with includeArchived');
    // domain filter (subdomain matches, www stripped)
    r = await api('GET', '/api/articles?domain=rust-lang.org');
    assert.strictEqual(r.body.articles.length, 1, 'domain filter matches subdomain');
    r = await api('GET', '/api/articles?domain=example.com&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 2, 'domain filter scopes to domain');
    // highlighted filter
    r = await api('GET', '/api/articles?highlighted=1&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 1, 'highlighted filter');
    assert.strictEqual(r.body.articles[0].id, articleId);
    // web: search form + results
    res = await fetch(BASE + '/?q=borrow', { headers: { Cookie: bobCookie } });
    html = await res.text();
    assert.ok(html.includes('No articles match'), "search is per-user (bob finds nothing)");
    res = await fetch(BASE + '/?q=borrow&hl=any', { headers: { Cookie: aliceCookie2 } });
    html = await res.text();
    assert.ok(html.includes('Ownership Explained'), 'web search finds article');
    assert.ok(html.includes('1 result'), 'web search shows count');

    // ---- length/highlight filters + saved views ---------------------------
    r = await api('GET', '/api/articles?minWords=5&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 1, 'minWords filter');
    assert.strictEqual(r.body.articles[0].title, 'Ownership Explained');
    r = await api('GET', '/api/articles?maxWords=4&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 2, 'maxWords filter');
    r = await api('GET', '/api/articles?minHighlights=1&includeArchived=1');
    assert.strictEqual(r.body.articles.length, 1, 'minHighlights filter');
    assert.strictEqual(r.body.articles[0].id, articleId);

    r = await api('POST', '/api/views', { name: 'Long reads', filters: { minWords: 5 } });
    assert.strictEqual(r.status, 201);
    const viewId = r.body.id;
    r = await api('GET', '/api/views');
    assert.strictEqual(r.body.views.length, 1);
    assert.strictEqual(r.body.views[0].name, 'Long reads');
    assert.strictEqual(r.body.views[0].filters.minWords, 5);

    res = await fetch(BASE + `/?view=v:${viewId}`, { headers: { Cookie: aliceCookie2 } });
    html = await res.text();
    assert.ok(html.includes('Ownership Explained'), 'saved view filters the web list');
    assert.ok(html.includes('Long reads'), 'view chip rendered');

    res = await form('/views/save', { name: 'From example', domain: 'example.com', q: '', hl: '', len: '' }, aliceCookie2);
    assert.strictEqual(res.status, 303, 'save-as-view form works');
    r = await api('GET', '/api/views');
    assert.strictEqual(r.body.views.length, 2);

    r = await api('DELETE', `/api/views/${viewId}`);
    assert.strictEqual(r.body.ok, true);
    r = await api('GET', '/api/views');
    assert.strictEqual(r.body.views.length, 1);

    // ---- PDF import -------------------------------------------------------
    const pdfBuf = makeTestPdf('The PDF import pipeline extracted this sentence.');
    res = await fetch(BASE + '/api/import/pdf?filename=my-test-doc.pdf', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/pdf' },
      body: pdfBuf,
    });
    assert.strictEqual(res.status, 201, 'pdf import accepted');
    const pdfArticle = await res.json();
    assert.ok(pdfArticle.textContent.includes('extracted this sentence'), 'pdf text extracted');
    assert.strictEqual(pdfArticle.siteName, 'PDF');
    assert.ok(pdfArticle.title.includes('my test doc'), 'title from filename');

    // re-importing the same file dedupes by content hash
    res = await fetch(BASE + '/api/import/pdf?filename=my-test-doc.pdf', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/pdf' },
      body: pdfBuf,
    });
    assert.strictEqual((await res.json()).id, pdfArticle.id, 'pdf re-import dedupes');

    res = await fetch(BASE + '/api/import/pdf?filename=nope.pdf', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': 'application/pdf' },
      body: Buffer.from('this is not a pdf'),
    });
    assert.strictEqual(res.status, 400, 'non-pdf rejected');
    await api('DELETE', `/api/articles/${pdfArticle.id}`);

    // ---- EPUB import ------------------------------------------------------
    const epubBuf = makeTestEpub();
    const upload = (path, body, type = 'application/octet-stream') => fetch(BASE + path, {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}`, 'Content-Type': type },
      body,
    });

    res = await upload('/api/import/epub?filename=the-test-book.epub', epubBuf);
    assert.strictEqual(res.status, 201, 'epub import accepted');
    const epubArticle = await res.json();
    assert.ok(epubArticle.textContent.includes('extracted this sentence'), 'epub chapter 1 text');
    assert.ok(epubArticle.textContent.includes('second chapter'), 'epub chapter 2 text (whole spine read)');
    assert.ok(epubArticle.textContent.includes('second chapter. Onward.'), 'epub noteref mark dropped');
    assert.ok(!epubArticle.textContent.includes('footnote body'), 'epub footnote body dropped');
    assert.strictEqual(epubArticle.siteName, 'EPUB');
    assert.strictEqual(epubArticle.title, 'The Test Book', 'title from OPF metadata');
    assert.strictEqual(epubArticle.byline, 'A. Writer', 'author from OPF metadata');
    assert.ok(!/tracker\(|color:red/.test(epubArticle.html), 'scripts and styles stripped');
    assert.ok(epubArticle.html.includes('<h2>Chapter One</h2>'), 'headings kept, h1 demoted');
    assert.ok(epubArticle.wordCount > 10, 'epub word count computed');

    // re-importing the same book dedupes by content hash
    res = await upload('/api/import/epub?filename=the-test-book.epub', epubBuf);
    assert.strictEqual((await res.json()).id, epubArticle.id, 'epub re-import dedupes');

    // the sniffing endpoint the web uploader posts to takes either format,
    // regardless of the Content-Type the browser attaches
    res = await upload('/api/import/file?filename=sniffed.epub', epubBuf);
    assert.strictEqual((await res.json()).id, epubArticle.id, 'import/file detects EPUB');
    res = await upload('/api/import/file?filename=sniffed.pdf', makeTestPdf('Sniffed PDF text here.'));
    assert.strictEqual(res.status, 201, 'import/file detects PDF');
    const sniffedPdf = await res.json();
    assert.strictEqual(sniffedPdf.siteName, 'PDF');

    // wrong format for the endpoint, and files that are neither
    res = await upload('/api/import/epub?filename=actually.pdf', pdfBuf);
    assert.strictEqual(res.status, 400, 'a PDF posted to /import/epub is rejected');
    res = await upload('/api/import/file?filename=nope.txt', Buffer.from('just some text'));
    assert.strictEqual(res.status, 400, 'non-document rejected');
    // a ZIP that is not an EPUB: real archive, no container.xml
    const plainZip = Buffer.concat([Buffer.from([0x50, 0x4b, 0x03, 0x04]), Buffer.alloc(60)]);
    res = await upload('/api/import/file?filename=archive.zip', plainZip);
    assert.strictEqual(res.status, 400, 'plain ZIP rejected');

    await api('DELETE', `/api/articles/${epubArticle.id}`);
    await api('DELETE', `/api/articles/${sniffedPdf.id}`);
    console.log('  PDF + EPUB import ✔');

    // ---- MOBI import ------------------------------------------------------
    const mobiBuf = makeTestMobi();
    res = await upload('/api/import/file?filename=the-mobi-book.mobi', mobiBuf);
    assert.strictEqual(res.status, 201, 'import/file detects MOBI');
    const mobiArticle = await res.json();
    assert.strictEqual(mobiArticle.siteName, 'MOBI');
    assert.strictEqual(mobiArticle.title, 'The Mobi Book', 'title from EXTH 503');
    assert.strictEqual(mobiArticle.byline, 'M. Writer', 'author from EXTH 100');
    assert.ok(mobiArticle.textContent.includes('extracted this sentence — with “curly quotes”'), 'UTF-8 text decompressed');
    assert.ok(mobiArticle.textContent.includes('Paragraph 39 repeats words'), 'every text record read');
    assert.ok(mobiArticle.textContent.endsWith('The very last line of the book.'), 'trailing record data stripped');
    assert.ok(!/ª|»|�/.test(mobiArticle.textContent), 'no trailing-entry bytes leak into the text');
    assert.ok(mobiArticle.html.includes('<h2>Chapter One</h2>'), 'headings kept, h1 demoted');
    assert.ok(mobiArticle.textContent.includes('Area grew as r2 did. Then it stopped.'), 'note mark dropped, plain superscript kept');
    assert.ok(!mobiArticle.textContent.includes('Citation Nobody Wants'), 'note body dropped');
    res = await upload('/api/import/mobi?filename=again.mobi', mobiBuf);
    assert.strictEqual((await res.json()).id, mobiArticle.id, 'mobi re-import dedupes');
    res = await upload('/api/import/mobi?filename=locked.azw', makeTestMobi({ drm: true }));
    assert.strictEqual(res.status, 400, 'DRM-protected MOBI refused');
    assert.ok(/DRM/.test((await res.json()).error), 'and says why');
    res = await upload('/api/import/mobi?filename=actually.pdf', pdfBuf);
    assert.strictEqual(res.status, 400, 'a PDF posted to /import/mobi is rejected');
    await api('DELETE', `/api/articles/${mobiArticle.id}`);
    console.log('  MOBI import ✔');

    // ---- audio (podcast) import: stub now, transcript fills in the background
    const mp3Buf = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(64)]);
    res = await upload('/api/import/file?filename=My_Podcast_Episode.mp3', mp3Buf);
    assert.strictEqual(res.status, 202, 'audio import accepted as a background job');
    const audioArticle = await res.json();
    assert.strictEqual(audioArticle.siteName, 'Podcast');
    assert.ok(audioArticle.title.includes('My Podcast Episode'), 'title from filename, extension dropped');
    let transcribed = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${audioArticle.id}`);
      if ((r.body.textContent || '').includes('timber towers')) { transcribed = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(transcribed, 'transcript filled in in the background');
    assert.ok(/<p data-t="[\d.]+">They sway/.test(transcribed.html), 'silence gap starts a new paragraph');
    assert.ok(/^<p data-t="0\.00">/.test(transcribed.html), 'transcript paragraphs carry their start time');
    // re-uploading the same file returns the finished article, not a redo
    res = await upload('/api/import/file?filename=My_Podcast_Episode.mp3', mp3Buf);
    assert.strictEqual(res.status, 200, 'audio re-import is idempotent');
    assert.strictEqual((await res.json()).id, audioArticle.id, 'audio re-import dedupes');
    // ...unless the stored transcript predates paragraph times, which is what
    // the app plays an episode in step with. Re-sharing it is the chance to fix
    // that, since the audio is in hand.
    r = await api('POST', '/api/articles', {
      url: audioArticle.url, title: transcribed.title, siteName: 'Podcast',
      html: '<p>An old transcript with no times on it at all.</p>',
    });
    assert.strictEqual(r.body.id, audioArticle.id, 'the untimed transcript replaced the timed one');
    res = await upload('/api/import/file?filename=My_Podcast_Episode.mp3', mp3Buf);
    assert.strictEqual(res.status, 202, 'an untimed transcript is re-transcribed on re-share');
    let retimed = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${audioArticle.id}`);
      if (/data-t=/.test(r.body.html || '')) { retimed = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(retimed, 're-sharing an old episode gives its transcript paragraph times');
    // The Android share posts to the explicitly-named endpoint (it knows it is
    // sending audio) rather than letting /import/file sniff it, and URL-encodes
    // the episode's filename into the query.
    const mp3Buf2 = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(65)]);
    res = await upload('/api/import/audio?filename=' + encodeURIComponent('Shared Episode 1.mp3'), mp3Buf2);
    assert.strictEqual(res.status, 202, '/import/audio accepts a named audio upload');
    const shared = await res.json();
    assert.strictEqual(shared.siteName, 'Podcast');
    assert.strictEqual(shared.title, 'Shared Episode 1', 'encoded filename survives as the title');
    // A player's episode-id filename is not a title.
    const opaqueBuf = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(66)]);
    res = await upload('/api/import/audio?filename=45e41c9b-f365-4349-b5f6-9ce130ede034.mp3', opaqueBuf);
    const opaque = await res.json();
    assert.strictEqual(opaque.title, 'Podcast episode', 'episode-id filename replaced by a placeholder');
    await api('DELETE', `/api/articles/${opaque.id}`);
    res = await upload('/api/import/audio?filename=notaudio.mp3', Buffer.from('just some text'));
    assert.strictEqual(res.status, 400, '/import/audio rejects a file that is not audio');
    await api('DELETE', `/api/articles/${shared.id}`);

    await api('DELETE', `/api/articles/${audioArticle.id}`);
    console.log('  Audio (podcast) import + transcription ✔');

    // ---- Kindle highlights import: book article + real highlight rows ------
    const kindlePayload = {
      title: 'The Timber Tower', byline: 'A. Builder', asin: 'b00testasin',
      highlights: [
        { text: 'The wood can handle these forces easily.',
          before: ['Down on the deck you feel a gentle rocking.', 'Up on the mast it is amplified.'],
          after: ['But the people on the higher floors might not.'],
          location: '412' },
        { text: 'They had to weigh the building down with concrete.' },
      ],
    };
    r = await api('POST', '/api/import/kindle', kindlePayload);
    assert.strictEqual(r.status, 201, 'kindle import accepted');
    assert.strictEqual(r.body.article.siteName, 'Kindle');
    assert.strictEqual(r.body.article.url, 'kindle:B00TESTASIN', 'article keyed by ASIN');
    assert.strictEqual(r.body.article.archived, true, 'imported books arrive archived, not in the inbox');
    assert.strictEqual(r.body.highlightsAdded, 2, 'both highlights inserted');
    assert.ok(r.body.article.html.includes('gentle rocking'), 'context before kept');
    assert.ok(r.body.article.html.includes('higher floors'), 'context after kept');
    assert.ok(/<h2><a href="https:\/\/read\.amazon\.com[^>]*>Location 412 *<\/a><\/h2>/.test(r.body.article.html)
      || r.body.article.html.includes('>Location 412</a></h2>'), 'location heading kept, linked to the book');
    assert.ok(r.body.article.html.includes('<hr>'), 'sections separated');
    const kindleId = r.body.article.id;
    r = await api('GET', `/api/articles/${kindleId}/highlights`);
    assert.strictEqual(r.body.highlights.length, 2, 'highlight rows created');
    const kHl = r.body.highlights.find((h) => h.text.includes('wood can handle'));
    assert.strictEqual(kHl.paragraphIndex, 2, 'paragraph index points at the highlight paragraph');
    // traceability: the Kindle location rides on the highlight row itself
    assert.strictEqual(kHl.location, '412', 'kindle location stored on the highlight');
    assert.ok(r.body.highlights.some((h) => h.location === null),
      'a highlight with no location stores null rather than failing');
    // ...and the article body links that location back into the Kindle reader
    const kArt = await api('GET', `/api/articles/${kindleId}`);
    assert.ok(kArt.body.html.includes('read.amazon.com/?asin=B00TESTASIN&location=412'),
      'location heading deep-links to the book at that location');

    // the reader page shows the location and offers a way back to the book
    let kHtml = await (await fetch(BASE + `/read/${kindleId}`, { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(kHtml.includes('Location 412'), 'reader panel shows the Kindle location');
    assert.ok(kHtml.includes('open in Kindle'), 'reader offers a link back to the book');

    // markdown export carries book, author, location and the deep link
    const kMd = await (await fetch(BASE + '/api/highlights/export.md', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(kMd.includes('## The Timber Tower'), 'export names the book');
    assert.ok(kMd.includes('A. Builder'), 'export names the author');
    assert.ok(kMd.includes('[Location 412](https://read.amazon.com/?asin=B00TESTASIN&location=412)'),
      'export deep-links each highlight to its location in the book');

    // filtering: the highlights page can be narrowed to Kindle imports
    let hlPage = await (await fetch(BASE + '/highlights?src=kindle', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(hlPage.includes('The Timber Tower'), 'src=kindle keeps Kindle books');
    hlPage = await (await fetch(BASE + '/highlights?src=email', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(!hlPage.includes('The Timber Tower'), 'another source filters the Kindle book out');
    // and so can the article list
    const listPage = await (await fetch(BASE + '/?src=kindle', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(listPage.includes('The Timber Tower'), 'article list filters to Kindle books');
    // the API offers the same source filter (archived books are only reachable
    // with includeArchived, which is how an imported book arrives)
    r = await api('GET', '/api/articles?source=kindle&includeArchived=1');
    assert.ok(r.body.articles.length >= 1, 'API filters articles by source');
    assert.ok(r.body.articles.every((a) => a.source === 'kindle'), 'only kindle articles come back');
    r = await api('GET', '/api/articles?source=email&includeArchived=1');
    assert.ok(!r.body.articles.some((a) => a.url === 'kindle:B00TESTASIN'),
      'a different source excludes the Kindle book');
    // re-scrape: same payload again → no duplicate highlights, same article
    // a book unarchived by hand must not be re-archived by the next scrape
    await api('PATCH', `/api/articles/${kindleId}`, { archived: false });
    r = await api('POST', '/api/import/kindle', kindlePayload);
    assert.strictEqual(r.body.article.archived, false,
      're-import leaves a hand-unarchived book alone');
    await api('PATCH', `/api/articles/${kindleId}`, { archived: true });
    r = await api('POST', '/api/import/kindle', kindlePayload);
    assert.strictEqual(r.body.article.id, kindleId, 'kindle re-import dedupes by ASIN');
    assert.strictEqual(r.body.highlightsAdded, 0, 're-import adds no duplicate highlights');
    assert.strictEqual(r.body.highlightsRelocated, 0, 'nothing to relocate when locations already match');
    // a book imported before locations existed picks them up on re-import,
    // without duplicating or re-creating the highlight
    const moved = { ...kindlePayload, highlights: kindlePayload.highlights.map(
      (h, i) => (i === 0 ? { ...h, location: '999' } : h)) };
    r = await api('POST', '/api/import/kindle', moved);
    assert.strictEqual(r.body.highlightsAdded, 0, 'relocating adds no highlights');
    assert.strictEqual(r.body.highlightsRelocated, 1, 're-import backfills a changed location');
    r = await api('GET', `/api/articles/${kindleId}/highlights`);
    assert.strictEqual(r.body.highlights.length, 2, 'still two highlights after relocating');
    assert.ok(r.body.highlights.some((h) => h.location === '999'), 'new location stored on the same row');

    // ---- photo highlights: read a page / cover, then file the passage
    const jpeg = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.alloc(64)]);
    const postImage = async (p, buf) => {
      const res = await fetch(BASE + p, { method: 'POST', headers: { Authorization: HEADERS.Authorization }, body: buf });
      return { status: res.status, body: await res.json() };
    };
    r = await postImage('/api/photo/page', jpeg);
    assert.strictEqual(r.status, 200, 'page photo read');
    assert.strictEqual(r.body.page, '42');
    assert.strictEqual(r.body.marked, 'A passage the reader underlined in pencil.');
    assert.strictEqual(r.body.paragraphs.length, 2);
    r = await postImage('/api/photo/cover', jpeg);
    assert.deepStrictEqual(r.body, { title: 'The Photographed Book', author: 'A. Writer' }, 'cover photo read');
    r = await postImage('/api/photo/page', Buffer.from('not an image'));
    assert.strictEqual(r.status, 400, 'non-image rejected');
    // a new book, by title
    r = await api('POST', '/api/highlight-books/highlights',
      { title: 'The Photographed Book', byline: 'A. Writer', text: 'First photographed passage.', page: '42' });
    assert.strictEqual(r.status, 201, 'photo highlight saved into a new book');
    const photoBookId = r.body.article.id;
    assert.strictEqual(r.body.article.source, 'photo');
    assert.strictEqual(r.body.highlight.paragraphIndex, 0);
    // the same title again (any case) lands in the same book, next paragraph
    r = await api('POST', '/api/highlight-books/highlights',
      { title: 'the photographed book', text: 'Second passage.', note: 'my thought' });
    assert.strictEqual(r.body.article.id, photoBookId, 'same title reuses the book');
    assert.strictEqual(r.body.highlight.paragraphIndex, 1, 'appended after the first passage');
    r = await api('POST', '/api/highlight-books/highlights', { articleId: photoBookId, text: 'Second passage.' });
    assert.strictEqual(r.status, 200, 'retrying the same passage does not duplicate it');
    r = await api('GET', `/api/articles/${photoBookId}`);
    assert.strictEqual(r.body.html,
      '<h2>Page 42</h2>\n<p>First photographed passage.</p>\n<hr>\n<p>Second passage.</p>', 'book body holds both passages');
    // into an existing Kindle book; a Kindle re-scrape keeps it
    r = await api('POST', '/api/highlight-books/highlights', { articleId: kindleId, text: 'Photographed into the Kindle book.', page: '7' });
    assert.strictEqual(r.status, 201, 'photo highlight saved into a Kindle book');
    r = await api('GET', '/api/highlight-books');
    assert.ok(r.body.books.some((b) => b.id === kindleId && b.source === 'kindle'), 'Kindle book listed');
    assert.ok(r.body.books.some((b) => b.id === photoBookId && b.highlights === 2), 'photo book listed with its count');
    r = await api('POST', '/api/import/kindle', kindlePayload);
    r = await api('GET', `/api/articles/${kindleId}`);
    assert.ok(r.body.html.includes('Photographed into the Kindle book.'), 'Kindle re-import keeps the photographed passage');
    const paras = [...r.body.html.matchAll(/<p>([\s\S]*?)<\/p>/g)].map((m) => m[1]);
    r = await api('GET', `/api/articles/${kindleId}/highlights`);
    const ph = r.body.highlights.find((h) => h.text === 'Photographed into the Kindle book.');
    assert.strictEqual(paras[ph.paragraphIndex], 'Photographed into the Kindle book.', 'and its highlight still points at it');
    r = await api('POST', '/api/highlight-books/highlights', { articleId: 'orphan01', text: 'x' });
    assert.strictEqual(r.status, 404, 'only highlight books accept photo highlights');
    // one call: read the photo and file the marked passage (the phone's background queue)
    r = await postImage(`/api/highlight-books/photo?articleId=${photoBookId}`, jpeg);
    assert.strictEqual(r.status, 201, 'photo read and filed in one call');
    assert.strictEqual(r.body.highlight.text, 'A passage the reader underlined in pencil.', 'the marked passage is the highlight');
    assert.strictEqual(r.body.highlight.location, '42', 'page number kept');
    assert.strictEqual(r.body.marked, true);
    r = await postImage('/api/highlight-books/photo?title=' + encodeURIComponent('Another Photo Book'), jpeg);
    assert.strictEqual(r.status, 201, 'one-call photo makes a new book by title');
    assert.strictEqual(r.body.article.title, 'Another Photo Book');
    // nothing marked: the paragraphs wholly inside the crop, not the cut-off ones
    const unmarked = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff, 0xe0]), Buffer.alloc(64, 1)]);
    r = await postImage(`/api/highlight-books/photo?articleId=${photoBookId}`, unmarked);
    assert.strictEqual(r.status, 201);
    assert.strictEqual(r.body.highlight.text, 'A whole paragraph inside the crop.\n\nAnother whole one.',
      'unmarked crop keeps only its complete paragraphs');
    assert.strictEqual(r.body.marked, false);
    console.log('  Photo highlights ✔');
    r = await api('POST', '/api/import/kindle', { title: '', highlights: [] });
    assert.strictEqual(r.status, 400, 'kindle import requires a title');
    // a runaway highlight (mis-tap spanning >3 pages, ~5000+ chars) is dropped
    r = await api('POST', '/api/import/kindle', {
      title: 'Runaway Book', asin: 'B00RUNAWAY',
      highlights: [{ text: 'A normal-sized highlight.' }, { text: 'z'.repeat(6000) }],
    });
    assert.strictEqual(r.status, 201, 'kindle import with a runaway highlight still lands');
    assert.strictEqual(r.body.highlights, 1, 'runaway highlight dropped from the import');
    assert.strictEqual(r.body.highlightsAdded, 1);
    assert.ok(!r.body.article.html.includes('zzzz'), 'runaway text kept out of the article body');
    await api('DELETE', `/api/articles/${r.body.article.id}`);
    await api('DELETE', `/api/articles/${kindleId}`);
    console.log('  Kindle highlights import ✔');

    // web highlight creation (what the reader's selection button does)
    r = await api('POST', `/api/articles/${articleId}/highlights`,
      { text: 'Then it got worse.', clientId: 'web-test-1' },
      { Cookie: aliceCookie2, 'Content-Type': 'application/json' });
    assert.strictEqual(r.status, 201, 'session cookie can create highlights');
    await api('DELETE', `/api/highlights/${r.body.id}`);

    // ---- save by URL (Android share): responds fast, fills in the background --
    r = await api('POST', '/api/save-url', { url: `Check this out http://127.0.0.1:${MOCK_PAGE_PORT}/post` });
    assert.strictEqual(r.status, 201, 'save-url creates a placeholder article immediately');
    assert.strictEqual(r.body.url, `http://127.0.0.1:${MOCK_PAGE_PORT}/post`, 'URL extracted from shared text');
    const savedUrlId = r.body.id;
    // background fetch fills the real title + text shortly after
    let filled = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${savedUrlId}`);
      if (r.body.title === 'Shared Page Title') { filled = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(filled, 'title pulled from the page in the background');
    assert.ok((filled.textContent || '').includes('shared article body'), 'page text captured');
    assert.strictEqual(filled.imageUrl, `http://127.0.0.1:${MOCK_PAGE_PORT}/thumb.jpg`, 'og:image resolved to absolute url');
    // idempotent: sharing the same URL again returns the existing article
    r = await api('POST', '/api/save-url', { url: `http://127.0.0.1:${MOCK_PAGE_PORT}/post` });
    assert.strictEqual(r.status, 200);
    assert.ok(r.body.alreadySaved, 're-sharing a URL is idempotent');
    r = await api('POST', '/api/save-url', { url: 'not a url' });
    assert.strictEqual(r.status, 400, 'non-URL rejected');

    // ---- bulk archive older than N days ----------------------------------
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/ancient', title: 'Ancient Article',
      html: '<p>Old.</p>', savedAt: Date.now() - 400 * 24 * 60 * 60 * 1000,
    });
    const ancientId = r.body.id;
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/recent', title: 'Recent Article', html: '<p>New.</p>',
    });
    const recentId = r.body.id;
    // ---- Archive ordering: by when it was ARCHIVED, not when it was saved ----
    // An article saved long ago but archived just now must come first; the
    // Archive list is a record of what you filed away, not of what you saved.
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/old-save-new-archive', title: 'Old save, archived just now',
      html: '<p>Body.</p>', savedAt: Date.now() - 200 * 24 * 60 * 60 * 1000,
    });
    const oldSaveId = r.body.id;
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/new-save-old-archive', title: 'Recent save, archived long ago',
      html: '<p>Body.</p>',
    });
    const newSaveId = r.body.id;
    // archive the recently-saved one first, then the old one
    await api('PATCH', `/api/articles/${newSaveId}`, { archived: true });
    await new Promise((res2) => setTimeout(res2, 20));
    await api('PATCH', `/api/articles/${oldSaveId}`, { archived: true });
    r = await api('GET', `/api/articles/${oldSaveId}`);
    assert.ok(r.body.archived, 'the old-saved article is archived');
    let archiveHtml = await (await fetch(BASE + '/?view=archive&sort=newest', { headers: { Cookie: aliceCookie2 } })).text();
    const posOld = archiveHtml.indexOf('Old save, archived just now');
    const posNew = archiveHtml.indexOf('Recent save, archived long ago');
    assert.ok(posOld >= 0 && posNew >= 0, 'both archived articles are on the archive page');
    assert.ok(posOld < posNew, 'archive is ordered by when things were archived, not saved');
    // the Inbox chip must not look selected while on the Archive tab
    assert.ok(!/view-chip active[^>]*>\s*<a href="\/">Inbox/.test(archiveHtml),
      'Inbox chip is not marked active on the Archive tab');
    const inboxHtml = await (await fetch(BASE + '/', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(/view-chip active[^>]*>\s*<a href="\/">Inbox/.test(inboxHtml),
      'Inbox chip IS marked active on the inbox');
    // unarchiving clears the stamp so it cannot resurface in the archive order
    await api('PATCH', `/api/articles/${oldSaveId}`, { archived: false });
    r = await api('GET', `/api/articles/${oldSaveId}`);
    assert.strictEqual(r.body.archived, false, 'unarchived again');
    archiveHtml = await (await fetch(BASE + '/?view=archive&sort=newest', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(!archiveHtml.includes('Old save, archived just now'), 'unarchived article leaves the archive');
    await api('DELETE', `/api/articles/${oldSaveId}`);
    await api('DELETE', `/api/articles/${newSaveId}`);
    console.log('  Archive ordering + view chips ✔');

    // ---- Books: chapters grouped in reading order, one row in the lists ----
    {
      const page = async (p) => (await fetch(BASE + p, { headers: { Cookie: aliceCookie2 } })).text();
      const ch = [];
      for (const n of [1, 2, 3]) {
        r = await api('POST', '/api/articles', {
          url: `https://serial.example/ch${n}`, title: `Serial chapter ${n}`, html: `<p>Chapter ${n} begins here.</p>${Array.from({ length: 30 }, (_, i) => `<p>Paragraph ${i + 1} of chapter ${n} carries the story on, as a serial does, with its own words in every line.</p>`).join('')}`,
        });
        ch.push(r.body.id);
      }
      r = await api('POST', '/api/books', { title: 'The Serial', articleIds: [ch[0], ch[1]] });
      assert.strictEqual(r.status, 201, 'book created');
      const bookId = r.body.id;
      assert.deepStrictEqual(r.body.chapters.map((c) => c.id), [ch[0], ch[1]], 'chapters in the given order');
      r = await api('POST', `/api/books/${bookId}/chapters`, { articleId: ch[2] });
      assert.deepStrictEqual(r.body.chapters.map((c) => c.id), ch, 'added chapter goes last');
      r = await api('POST', `/api/books/${bookId}/chapters`, { articleId: 'nope' });
      assert.strictEqual(r.status, 400, 'unknown article rejected');
      r = await api('GET', '/api/books/doesnotexist');
      assert.strictEqual(r.status, 404, 'unknown book 404s');
      r = await api('GET', '/api/books');
      assert.deepStrictEqual(r.body.books.find((b) => b.id === bookId).chapters, ch, 'listed with its chapter ids');

      // The article says which book it is in, and who its neighbours are.
      r = await api('GET', `/api/articles/${ch[1]}`);
      assert.strictEqual(r.body.book.id, bookId);
      assert.strictEqual(r.body.book.index, 1);
      assert.strictEqual(r.body.book.prev.id, ch[0]);
      assert.strictEqual(r.body.book.next.id, ch[2]);

      // Inbox: one row for the book, standing for its first unread chapter.
      let inbox = await page('/?sort=newest');
      assert.strictEqual((inbox.match(/data-book-id="/g) || []).length, 1, 'one book row in the inbox');
      assert.ok(inbox.includes('The Serial'), 'book row shows the book title');
      assert.ok(/up next: <a[^>]*>Serial chapter 1</.test(inbox), 'book row points at chapter 1');
      assert.ok(!inbox.includes('>Serial chapter 2<'), 'other chapters are folded into the book');
      const countBefore = (await api('GET', '/api/articles')).body.articles.length;
      await api('PATCH', `/api/articles/${ch[0]}`, { archived: true });
      inbox = await page('/?sort=newest');
      assert.ok(/up next: <a[^>]*>Serial chapter 2</.test(inbox), 'after archiving ch1 the row moves on to ch2');
      let archive = await page('/?view=archive&sort=newest');
      assert.ok(/from: <a[^>]*>Serial chapter 1</.test(archive), 'archived chapter shows as the book in the archive');
      // A search still lists chapters individually, marked with their book.
      const found = await page('/?q=Serial+chapter&hl=any');
      assert.ok(found.includes('>Serial chapter 2<') && found.includes('>Serial chapter 3<'), 'search lists chapters');
      assert.ok(found.includes('in The Serial'), 'search rows name their book');
      // The API list (what the phone syncs) is never collapsed.
      assert.strictEqual((await api('GET', '/api/articles')).body.articles.length, countBefore - 1);

      // Reorder, the reader's chapter line, archive-all, remove, delete.
      r = await api('PATCH', `/api/books/${bookId}`, { title: 'The Serial (revised)', chapters: [ch[2], ch[0], ch[1]] });
      assert.strictEqual(r.body.title, 'The Serial (revised)');
      assert.deepStrictEqual(r.body.chapters.map((c) => c.id), [ch[2], ch[0], ch[1]], 'reordered');
      const reader = await page(`/read/${ch[0]}`);
      assert.ok(reader.includes('chapter 2 of 3'), 'reader shows its place in the book');
      assert.ok(reader.includes('Next chapter: Serial chapter 2'), 'reader links the next chapter');
      const bookHtml = await page(`/books/${bookId}`);
      assert.ok(bookHtml.indexOf('>Serial chapter 3<') < bookHtml.indexOf('>Serial chapter 1<'), 'book page in reading order');
      assert.ok((await page('/books')).includes('The Serial (revised)'), 'books index lists it');
      r = await api('POST', `/api/books/${bookId}/archive`, { archived: true });
      assert.strictEqual(r.body.changed, 2, 'archive-all archives the unarchived chapters');
      inbox = await page('/?sort=newest');
      assert.ok(!inbox.includes('The Serial'), 'a fully archived book leaves the inbox');
      r = await api('DELETE', `/api/books/${bookId}/chapters/${ch[2]}`);
      assert.deepStrictEqual(r.body.chapters.map((c) => c.id), [ch[0], ch[1]], 'chapter removed');
      await api('DELETE', `/api/articles/${ch[1]}`);
      r = await api('GET', `/api/books/${bookId}`);
      assert.deepStrictEqual(r.body.chapters.map((c) => c.id), [ch[0]], 'deleting an article drops it from its book');
      r = await api('DELETE', `/api/books/${bookId}`);
      assert.strictEqual(r.body.ok, true);
      r = await api('GET', `/api/articles/${ch[0]}`);
      assert.strictEqual(r.body.book, null, 'deleting the book keeps its articles');
      await api('DELETE', `/api/articles/${ch[0]}`);
      await api('DELETE', `/api/articles/${ch[2]}`);
    }
    console.log('  Books ✔');

    // ---- badly-saved articles: flagged, kept out of the inbox, repairable
    const badUrl = 'https://paywalled.example.com/2026/09/17/world/a-story.html';
    r = await api('POST', '/api/articles', {
      url: badUrl,
      title: 'paywalled.example.com',
      excerpt: 'Fetch failed (403)',
      html: `<p>Couldn't fetch this page (HTTP 403). Original: ${badUrl}</p>`,
      source: 'android-share',
    });
    const badId = r.body.id;
    r = await api('GET', '/api/articles?problems=1');
    const flagged = r.body.articles.find((a) => a.id === badId);
    assert.ok(flagged, 'the failed save is flagged');
    assert.strictEqual(flagged.problem, true, 'and says so to the app');
    assert.ok(/403/.test(flagged.problemDetail), `with a reason (${flagged.problemDetail})`);
    r = await api('GET', '/api/articles?problems=0');
    assert.ok(!r.body.articles.some((a) => a.id === badId), 'and is left out when asked');

    let inboxNow = await (await fetch(BASE + '/', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(!inboxNow.includes(badId), 'a flagged article is not in the web inbox');
    const problemsHtml = await (await fetch(BASE + '/?problems=1', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(problemsHtml.includes(badId), 'it is in the Problems list');
    assert.ok(/problem-note/.test(problemsHtml), 'which says why');

    // The extension's automatic re-save is what fixes these, so they have to
    // reach it — whatever their age or how they were saved.
    r = await api('GET', '/api/resave-candidates');
    assert.ok(r.body.articles.some((a) => a.id === badId), 'flagged articles are offered for re-save');

    // A real capture of the same page clears the flag, with no unflag step.
    const realText = Array.from({ length: 120 }, (_, i) => `sentence ${i} of the actual article`).join('. ');
    r = await api('POST', '/api/articles', {
      url: badUrl, title: 'A Story', html: `<p>${realText}</p>`, source: 'browser-page', autoResave: true,
    });
    assert.ok(!r.body.skipped, `the re-save was accepted (${r.body.skipped || ''})`);
    r = await api('GET', '/api/articles?problems=1');
    assert.ok(!r.body.articles.some((a) => a.id === badId), 're-saving it clears the flag');
    inboxNow = await (await fetch(BASE + '/', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(inboxNow.includes(badId), 'and it returns to the inbox');
    await api('DELETE', `/api/articles/${badId}`);
    console.log('  Bad saves flagged, hidden, and repaired ✔');

    // ---- audio is spooled to disk as it arrives, within a limit
    {
      const { spoolStream } = require('./feeds');
      const file = path.join(os.tmpdir(), `earmark-spool-${process.pid}`);
      const bytes = [Buffer.from('ID3'), Buffer.alloc(97)];
      const got = await spoolStream(bytes, file, 100);
      assert.strictEqual(got.size, 100, 'a file right at the limit is taken');
      assert.strictEqual(got.hash, require('crypto').createHash('sha256').update(Buffer.concat(bytes)).digest('hex'));
      assert.ok(fs.readFileSync(file).equals(Buffer.concat(bytes)), 'written as sent');
      await assert.rejects(spoolStream(bytes, file, 99, 'too big'), /too big/, 'one past the limit is refused');
      assert.ok(!fs.existsSync(file), 'and leaves nothing on disk');
    }

    // ---- podcast subscriptions: new episodes arrive on their own
    const episodeBytes = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(96)]);
    let feedItems = `<item><title>An episode from before I subscribed</title>
      <guid>old-1</guid>
      <enclosure url="${BASE.replace('/api', '')}/feed-episode.mp3?n=0" type="audio/mpeg"/></item>`;
    const feedServer = await new Promise((resolve) => {
      const srv = http.createServer((req2, res2) => {
        if (req2.url.startsWith('/feed-episode.mp3')) {
          res2.writeHead(200, { 'Content-Type': 'audio/mpeg', 'Content-Length': episodeBytes.length });
          return res2.end(episodeBytes);
        }
        res2.writeHead(200, { 'Content-Type': 'application/rss+xml' });
        res2.end(`<?xml version="1.0"?><rss><channel><title>Test Show</title>${feedItems}</channel></rss>`);
      });
      srv.listen(PORT + 5, () => resolve(srv));
    });
    const feedBase = `http://127.0.0.1:${PORT + 5}`;

    r = await api('POST', '/api/feeds', { url: `${feedBase}/rss` });
    assert.strictEqual(r.status, 201, 'subscribed to the feed');
    assert.strictEqual(r.body.title, 'Test Show', 'the feed names itself');
    assert.strictEqual(r.body.existingEpisodes, 1, 'the episode already in it is counted');
    const feedId = r.body.id;

    // Nothing is imported by subscribing — that is the whole policy.
    r = await api('POST', '/api/feeds/check');
    assert.strictEqual(r.body.episodes, 0, 'the back catalogue is left alone');

    // A new episode is published.
    const episode2 = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(97)]);
    feedItems = `<item><title>A brand new episode</title><guid>new-1</guid>
      <pubDate>${new Date().toUTCString()}</pubDate>
      <enclosure url="${feedBase}/feed-episode.mp3?n=1" type="audio/mpeg"/></item>` + feedItems;
    feedServer.removeAllListeners('request');
    feedServer.on('request', (req2, res2) => {
      if (req2.url.startsWith('/feed-episode.mp3')) {
        res2.writeHead(200, { 'Content-Type': 'audio/mpeg', 'Content-Length': episode2.length });
        return res2.end(episode2);
      }
      res2.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      res2.end(`<?xml version="1.0"?><rss><channel><title>Test Show</title>${feedItems}</channel></rss>`);
    });

    r = await api('POST', '/api/feeds/check');
    assert.strictEqual(r.body.episodes, 1, 'the new episode is taken');
    r = await api('GET', '/api/articles?limit=200');
    const episodeArticle = r.body.articles.find((a) => a.title === 'A brand new episode');
    assert.ok(episodeArticle, 'it became an article');
    assert.strictEqual(episodeArticle.siteName, 'Test Show', 'titled with the show');
    assert.strictEqual(episodeArticle.source, 'podcast-feed');
    assert.strictEqual(episodeArticle.audioUrl, `${feedBase}/feed-episode.mp3?n=1`,
      'carrying the audio url, which is how the phone plays the episode itself');

    // ...transcribed like any other episode, and not taken twice.
    let feedTranscript = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${episodeArticle.id}`);
      if ((r.body.textContent || '').includes('timber towers')) { feedTranscript = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(feedTranscript, 'the episode transcribes in the background');
    assert.ok(/data-t=/.test(feedTranscript.html), 'with paragraph times for playback');
    r = await api('POST', '/api/feeds/check');
    assert.strictEqual(r.body.episodes, 0, 'a second check takes nothing again');

    // The server keeps the very bytes it transcribed, for the phone to play:
    // a host stitches different ads into each download, so a copy of its own
    // would not match the transcript's times.
    const epUrl = `${BASE}/api/articles/${episodeArticle.id}/episode`;
    const auth = { Authorization: `Bearer ${TOKEN}` };
    let epResp = await fetch(epUrl, { headers: auth });
    assert.strictEqual(epResp.status, 200, 'the transcribed episode is served');
    assert.strictEqual(epResp.headers.get('content-type'), 'audio/mpeg');
    assert.ok(Buffer.from(await epResp.arrayBuffer()).equals(episode2), 'byte for byte what was transcribed');
    epResp = await fetch(epUrl, { headers: { ...auth, Range: 'bytes=3-9' } });
    assert.strictEqual(epResp.status, 206, 'with ranges');
    assert.ok(Buffer.from(await epResp.arrayBuffer()).equals(episode2.subarray(3, 10)));
    r = await api('PATCH', `/api/articles/${episodeArticle.id}`, { archived: true });
    epResp = await fetch(epUrl, { headers: auth });
    assert.strictEqual(epResp.status, 404, 'archiving the episode lets its audio go');

    r = await api('GET', '/api/feeds');
    assert.strictEqual(r.body.feeds.length, 1, 'the subscription is listed');
    assert.strictEqual(r.body.feeds[0].episodes, 1, 'with what it has brought in');
    r = await api('DELETE', `/api/feeds/${feedId}`);
    assert.strictEqual(r.status, 200, 'unsubscribed');
    r = await api('GET', '/api/feeds');
    assert.strictEqual(r.body.feeds.length, 0, 'and it is gone');
    await api('DELETE', `/api/articles/${episodeArticle.id}`);

    // ---- many feeds at once, and feeds that wait to be asked
    const opml = `<?xml version="1.0"?><opml><body>
      <outline text="Two" type="rss" xmlUrl="${feedBase}/rss2" htmlUrl="https://two.example.com/"/>
      <outline text="Three" type="rss" xmlUrl="${feedBase}/rss3?a=1&amp;b=2"/></body></opml>`;
    r = await api('POST', '/api/feeds/import', { text: opml, autoProcess: false });
    assert.strictEqual(r.status, 200);
    assert.deepStrictEqual(r.body.results.map((x) => [x.url, x.ok]),
      [[`${feedBase}/rss2`, true], [`${feedBase}/rss3?a=1&b=2`, true]], 'OPML feeds subscribed, htmlUrl ignored');
    r = await api('POST', '/api/feeds/import', { text: `${feedBase}/rss2\nhttp://127.0.0.1:1/nothing-here` });
    assert.strictEqual(r.body.results[0].alreadySubscribed, true, 'a repeat is reported, not re-added');
    assert.strictEqual(r.body.results[1].ok, false, 'a dead feed fails on its own line');
    r = await api('POST', '/api/feeds/import', { text: 'no urls in this' });
    assert.strictEqual(r.status, 400, 'nothing to import is an error');
    r = await api('GET', '/api/feeds');
    assert.strictEqual(r.body.feeds.length, 2);
    assert.ok(r.body.feeds.every((f) => f.autoProcess === false), 'imported with auto-download off');
    // Imported together, so they can share an addedAt: find each by url, not order.
    const fTwo = r.body.feeds.find((f) => f.url.endsWith('/rss2'));
    const fThree = r.body.feeds.find((f) => f.url.includes('/rss3'));
    assert.ok(fTwo && fThree);

    // A new episode arrives: written down as waiting, nothing downloaded.
    const episode3 = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(98)]);
    let episodeHits = 0;
    feedItems = `<item><title>Waiting episode</title><guid>new-2</guid><itunes:duration>1:30:00</itunes:duration>
      <description><![CDATA[<p>In this one: <a href="https://example.com/x">a link</a></p>]]></description>
      <enclosure url="${feedBase}/feed-episode.mp3?n=2" type="audio/mpeg"/></item>` + feedItems;
    feedServer.removeAllListeners('request');
    feedServer.on('request', (req2, res2) => {
      if (req2.url.startsWith('/feed-episode.mp3')) {
        episodeHits++;
        res2.writeHead(200, { 'Content-Type': 'audio/mpeg', 'Content-Length': episode3.length });
        return res2.end(episode3);
      }
      res2.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      res2.end(`<?xml version="1.0"?><rss><channel><title>Test Show</title>${feedItems}</channel></rss>`);
    });
    r = await api('POST', '/api/feeds/check');
    assert.strictEqual(r.body.episodes, 0, 'auto-download off takes nothing');
    assert.strictEqual(episodeHits, 0, 'and downloads nothing');
    r = await api('GET', '/api/feeds');
    for (const f of r.body.feeds) {
      assert.deepStrictEqual(f.pending.map((p) => [p.guid, p.title, p.durationS]),
        [['new-2', 'Waiting episode', 5400]], 'the new episode waits, with its details');
    }
    r = await api('POST', '/api/feeds/check');
    r = await api('GET', '/api/feeds');
    assert.ok(r.body.feeds.every((f) => f.pendingCount === 1), 'a second check does not list it twice');
    let settingsHtml = await (await fetch(BASE + '/settings', { headers: { Cookie: aliceCookie2 } })).text();
    assert.ok(settingsHtml.includes('Waiting episode') && settingsHtml.includes('take-ep'), 'waiting episodes are on Settings');
    assert.ok(settingsHtml.includes('id="feed-urls"'), 'with the multi-feed import box');

    r = await api('GET', '/api/podcasts');
    assert.strictEqual(r.body.shows.length, 2, 'the Podcasts tab lists the shows');
    assert.strictEqual(r.body.waiting.length, 2, 'and every waiting episode, across shows');
    assert.ok(r.body.waiting.every((w) => w.guid === 'new-2' && w.feedId && w.url), 'each names its show');

    r = await api('GET', `/api/feeds/${fThree.id}/episodes/notes?guid=new-2`);
    assert.strictEqual(r.body.notes, '<p>In this one: <a href="https://example.com/x">a link</a></p>',
      'a waiting episode has its show notes');
    r = await api('GET', `/api/feeds/${fThree.id}/episodes/notes?guid=old-1`);
    assert.strictEqual(r.status, 200, 'older episodes have notes too, read from the feed');
    assert.strictEqual(r.body.notes, '', 'none given');
    r = await api('GET', `/api/feeds/${fThree.id}/episodes/notes?guid=nope`);
    assert.strictEqual(r.status, 404, 'an episode not in the feed');

    r = await api('POST', `/api/feeds/${fThree.id}/episodes/dismiss`, { guid: 'new-2' });
    assert.strictEqual(r.status, 200, 'dismissed');
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/take`, { guid: 'new-2' });
    assert.strictEqual(r.status, 404, 'a dismissed episode is no longer waiting');
    r = await api('GET', '/api/podcasts');
    assert.strictEqual(r.body.waiting.length, 1, 'an archived episode leaves the list');
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/restore`, { guid: 'new-2' });
    assert.strictEqual(r.status, 200, 'undo puts it back');
    r = await api('GET', '/api/podcasts');
    assert.strictEqual(r.body.waiting.length, 2, 'waiting again');
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/dismiss`, { guid: 'new-2' });
    r = await api('POST', `/api/feeds/${fTwo.id}/episodes/take`, { guid: 'new-2' });
    assert.strictEqual(r.status, 200, 'taken on request');
    assert.strictEqual(episodeHits, 1, 'downloaded once, now');
    const takenId = r.body.articleId;
    r = await api('GET', `/api/articles/${takenId}`);
    assert.strictEqual(r.body.title, 'Waiting episode');
    assert.strictEqual(r.body.source, 'podcast-feed');
    // The podcast app's sync asks for episodes only.
    r = await api('GET', '/api/articles?includeArchived=1&podcasts=1');
    assert.ok(r.body.articles.some((a) => a.id === takenId), 'podcasts=1 lists the episode');
    assert.ok(r.body.articles.every((a) => a.audioUrl || a.url.startsWith('audio:')), 'podcasts=1 lists only episodes');
    r = await api('GET', '/api/articles?includeArchived=1');
    assert.ok(r.body.articles.some((a) => !a.audioUrl && !a.url.startsWith('audio:')), 'articles exist to be left out');
    r = await api('GET', '/api/feeds');
    assert.ok(r.body.feeds.every((f) => f.pendingCount === 0), 'nothing left waiting');
    assert.strictEqual(r.body.feeds.find((f) => f.id === fTwo.id).episodes, 1, 'counted as brought in');
    r = await api('GET', '/api/podcasts');
    assert.deepStrictEqual(r.body.episodes, [{ articleId: takenId, feedId: fTwo.id }], 'the taken episode is tied to its show');
    r = await api('GET', `/api/feeds/${fTwo.id}/episodes/notes?articleId=${takenId}`);
    assert.ok(r.body.notes.includes('a link') && r.body.guid === 'new-2', 'notes of a processed episode, by article');
    r = await api('POST', `/api/feeds/${fTwo.id}/episodes/restore`, { guid: 'new-2' });
    assert.strictEqual(r.status, 404, 'a taken episode cannot be put back on the waiting list');

    r = await api('PATCH', `/api/feeds/${fTwo.id}`, { autoProcess: true });
    assert.strictEqual(r.status, 200);
    r = await api('GET', '/api/feeds');
    assert.strictEqual(r.body.feeds.find((f) => f.id === fTwo.id).autoProcess, true, 'auto-download switched on');
    r = await api('PATCH', `/api/feeds/${fTwo.id}`, { autoProcess: 'yes' });
    assert.strictEqual(r.status, 400, 'the switch takes a boolean');

    // The back catalogue: everything in the feed, marked by what became of it.
    r = await api('GET', `/api/feeds/${fThree.id}/backlog`);
    assert.strictEqual(r.status, 200, 'backlog listed');
    const stateOf = (body, guid) => (body.items.find((i) => i.guid === guid) || {}).state;
    assert.strictEqual(stateOf(r.body, 'old-1'), 'available', 'pre-subscription episode is in the backlog');
    assert.strictEqual(stateOf(r.body, 'new-2'), 'available', 'an archived one can be picked again');
    r = await api('GET', `/api/feeds/${fTwo.id}/backlog`);
    assert.strictEqual(stateOf(r.body, 'new-2'), 'processed', 'a taken one shows as processed');
    assert.strictEqual(r.body.items.find((i) => i.guid === 'new-2').articleId, takenId);
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/take`, { guid: 'old-1' });
    assert.strictEqual(r.status, 404, 'without backlog:true only waiting episodes are taken');
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/take`, { guid: 'nope', backlog: true });
    assert.strictEqual(r.status, 404, 'a guid the feed does not list is refused');
    const episode4 = Buffer.concat([Buffer.from('ID3'), Buffer.alloc(99)]);
    feedServer.removeAllListeners('request');
    feedServer.on('request', (req2, res2) => {
      if (req2.url.startsWith('/feed-episode.mp3')) {
        res2.writeHead(200, { 'Content-Type': 'audio/mpeg', 'Content-Length': episode4.length });
        return res2.end(episode4);
      }
      res2.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      res2.end(`<?xml version="1.0"?><rss><channel><title>Test Show</title>${feedItems}</channel></rss>`);
    });
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/take`, { guid: 'old-1', backlog: true });
    assert.strictEqual(r.status, 200, 'an older episode is processed on request');
    const backlogId = r.body.articleId;
    assert.ok(backlogId, 'and becomes an article');
    r = await api('GET', `/api/feeds/${fThree.id}/backlog`);
    assert.strictEqual(stateOf(r.body, 'old-1'), 'processed', 'then shows as processed');
    r = await api('POST', `/api/feeds/${fThree.id}/episodes/take`, { guid: 'old-1', backlog: true });
    assert.strictEqual(r.status, 409, 'and is not processed twice');

    // The list and notes are stored at each check: showing them reads no feed.
    let feedHits = 0;
    let extraItem = `<item><title>Published since</title><guid>new-5</guid>
      <description>Fresh notes</description>
      <enclosure url="${feedBase}/feed-episode.mp3?n=5" type="audio/mpeg"/></item>`;
    feedServer.removeAllListeners('request');
    feedServer.on('request', (req2, res2) => {
      feedHits++;
      res2.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      res2.end(`<?xml version="1.0"?><rss><channel><title>Test Show</title>${extraItem}${feedItems}</channel></rss>`);
    });
    r = await api('GET', `/api/feeds/${fThree.id}/backlog`);
    assert.strictEqual(r.status, 200);
    assert.strictEqual(stateOf(r.body, 'old-1'), 'processed', 'states are current on a stored list');
    assert.strictEqual(stateOf(r.body, 'new-5'), undefined, 'the list is as of the last check');
    assert.strictEqual(feedHits, 0, 'and the feed was not fetched');
    await api('PATCH', `/api/feeds/${fThree.id}`, { autoProcess: false });
    await api('PATCH', `/api/feeds/${fTwo.id}`, { autoProcess: false });
    await api('POST', '/api/feeds/check');
    feedHits = 0;
    r = await api('GET', `/api/feeds/${fThree.id}/backlog`);
    assert.strictEqual(stateOf(r.body, 'new-5'), 'waiting', 'a check refreshes the stored list');
    assert.strictEqual(r.body.items.length, 4);
    r = await api('GET', `/api/feeds/${fThree.id}/episodes/notes?guid=new-5`);
    assert.strictEqual(r.body.notes, '<p>Fresh notes</p>');
    assert.strictEqual(feedHits, 0, 'neither list nor notes fetched the feed');
    // A host answering with an empty page does not wipe the stored list.
    extraItem = '';
    const keptItems = feedItems;
    feedItems = '';
    await api('POST', '/api/feeds/check');
    r = await api('GET', `/api/feeds/${fThree.id}/backlog`);
    assert.strictEqual(r.body.items.length, 4, 'the last good list is kept');
    feedItems = keptItems;

    for (const id of [takenId, backlogId]) for (let i = 0; i < 50; i++) { // let transcription finish before deleting
      r = await api('GET', `/api/articles/${id}`);
      if (!/Transcribing/.test(r.body.excerpt || '')) break;
      await new Promise((res2) => setTimeout(res2, 100));
    }
    await api('DELETE', `/api/articles/${takenId}`);
    await api('DELETE', `/api/articles/${backlogId}`);
    await api('DELETE', `/api/feeds/${fTwo.id}`);
    await api('DELETE', `/api/feeds/${fThree.id}`);
    feedServer.close();
    console.log('  Podcast subscriptions ✔');

    r = await api('POST', '/api/articles/bulk-archive', { olderThanDays: 365 });
    assert.ok(r.body.archived >= 1, 'bulk-archive archived at least the ancient article');
    r = await api('GET', `/api/articles/${ancientId}`);
    assert.strictEqual(r.body.archived, true, 'ancient article got archived');
    r = await api('GET', `/api/articles/${recentId}`);
    assert.strictEqual(r.body.archived, false, 'recent article left in the inbox');
    await api('DELETE', `/api/articles/${ancientId}`);
    await api('DELETE', `/api/articles/${recentId}`);

    // ---- server TTS (Kokoro) ---------------------------------------------
    // Saving an article pre-computes audio; metadata carries per-paragraph
    // offsets and the WAV streams back.
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/tts-article',
      title: 'Spoken Article',
      html: '<p>First paragraph to read aloud.</p><p>Second paragraph follows here.</p>',
    });
    assert.strictEqual(r.status, 201);
    const ttsId = r.body.id;
    let audio = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${ttsId}/audio`);
      if (r.body.ready) { audio = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(audio && audio.ready, 'server TTS produced audio on save');
    assert.strictEqual(audio.paragraphOffsetsMs.length, 2, 'one time offset per paragraph');
    assert.strictEqual(audio.paragraphOffsetsMs[0], 0, 'first paragraph starts at 0ms');
    assert.ok(audio.paragraphOffsetsMs[1] > 0, 'second paragraph starts later');
    // Audio is Opus when ffmpeg is present, else WAV — fetch by the reported format.
    const fmt = audio.format || 'wav';
    assert.ok(fmt === 'wav' || fmt === 'opus', `format is wav or opus (got ${fmt})`);
    let wr = await fetch(BASE + `/api/articles/${ttsId}/audio.${fmt}`, { headers: HEADERS });
    assert.strictEqual(wr.status, 200);
    const wbuf = Buffer.from(await wr.arrayBuffer());
    const magic = wbuf.toString('ascii', 0, 4);
    assert.strictEqual(magic, fmt === 'opus' ? 'OggS' : 'RIFF', `audio.${fmt} has the right container`);
    // Range requests work (the app seeks)
    wr = await fetch(BASE + `/api/articles/${ttsId}/audio.${fmt}`, { headers: { ...HEADERS, Range: 'bytes=0-43' } });
    assert.strictEqual(wr.status, 206, 'audio honors Range requests');

    // ---- LLM parse rescue -------------------------------------------------
    // A save flagged with fallbackHtml gets asynchronously re-extracted.
    r = await api('POST', '/api/articles', {
      url: 'https://paywalled.example.com/thin-article',
      title: 'Badly Parsed Article',
      html: '<p>You are reading a teaser.</p>',
      textContent: 'You are reading a teaser.',
      fallbackHtml: '<div class="page"><nav>menu</nav><div class="body">the real article text lives here</div></div>',
    });
    assert.strictEqual(r.status, 201);
    const rescueId = r.body.id;
    assert.ok(r.body.html.includes('teaser'), 'save responds immediately with the thin version');

    let rescued = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${rescueId}`);
      if (r.body.html && r.body.html.includes('rescued article body')) { rescued = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(rescued, 'article upgraded by the LLM rescue in the background');
    assert.ok(rescued.textContent.includes('rescued article body'), 'textContent replaced too');
    assert.strictEqual(rescued.title, 'Badly Parsed Article', 'title preserved through rescue');

    // a save without fallbackHtml is never sent to the LLM
    r = await api('POST', '/api/articles', {
      url: 'https://example.com/fine-article',
      title: 'Fine Article',
      html: '<p>Parsed fine.</p>',
      textContent: 'Parsed fine.',
    });
    const fineId = r.body.id;
    await new Promise((res2) => setTimeout(res2, 400));
    r = await api('GET', `/api/articles/${fineId}`);
    assert.strictEqual(r.body.html, '<p>Parsed fine.</p>', 'unflagged save untouched');
    await api('DELETE', `/api/articles/${rescueId}`);
    await api('DELETE', `/api/articles/${fineId}`);

    // ---- email-to-save webhook ------------------------------------------
    r = await api('GET', '/api/me');
    const aliceEmail = r.body.emailAddress;
    assert.ok(/^alice-[0-9a-f]{6}@in\.test$/.test(aliceEmail), 'account has an email alias');

    const emailPayload = {
      From: 'writer@newsletter.example',
      FromFull: { Email: 'writer@newsletter.example', Name: 'A Newsletter' },
      ToFull: [{ Email: aliceEmail, Name: '' }],
      Subject: 'Issue #42',
      MessageID: 'msg-abc-123',
      Date: 'Sat, 5 Jul 2026 10:00:00 +0000',
      HtmlBody: '<table><tr><td><h1>Issue #42</h1><script>evil()</script>'
        + '<p onclick="x()">Hello subscriber, welcome to another issue of this fine newsletter.</p>'
        + '<div>Here is the second paragraph with a bit more to say for itself.</div>'
        + '<p>Here is the second paragraph with a bit more to say for itself.</p></td></tr></table>',
      TextBody: 'Issue #42. Hello subscriber.',
    };
    // secret required
    let er = await fetch(BASE + '/api/inbound-email', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(emailPayload) });
    assert.strictEqual(er.status, 403, 'webhook rejects missing secret');
    er = await fetch(BASE + '/api/inbound-email?secret=wrong', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(emailPayload) });
    assert.strictEqual(er.status, 403, 'webhook rejects wrong secret');

    // delivery creates an article for alice
    er = await fetch(BASE + '/api/inbound-email?secret=whsec-test', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(emailPayload) });
    assert.strictEqual(er.status, 200);
    const emailArt = (await er.json()).id;
    assert.ok(emailArt, 'email becomes an article');

    r = await api('GET', `/api/articles/${emailArt}`);
    assert.strictEqual(r.body.title, 'Issue #42');
    assert.strictEqual(r.body.siteName, 'Email');
    assert.strictEqual(r.body.byline, 'A Newsletter');
    assert.ok(!r.body.html.includes('<script>'), 'script tags stripped from email html');
    assert.ok(!r.body.html.includes('onclick'), 'inline handlers stripped from email html');
    assert.ok(r.body.html.includes('Hello subscriber'), 'email body preserved');
    // Table-wrapped newsletter is segmented into real paragraphs, not one blob.
    assert.ok((r.body.html.match(/<p>/g) || []).length >= 2, 'email body split into paragraphs');
    // The paragraph repeated as <div> then <p> is de-duplicated.
    assert.strictEqual(
      (r.body.html.match(/second paragraph with a bit more/g) || []).length, 1,
      'duplicate email paragraph dropped'
    );

    // provider retries are idempotent (same MessageID)
    er = await fetch(BASE + '/api/inbound-email?secret=whsec-test', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(emailPayload) });
    assert.strictEqual((await er.json()).id, emailArt, 'redelivery dedupes by MessageID');

    // unknown recipient accepted but dropped
    er = await fetch(BASE + '/api/inbound-email?secret=whsec-test', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ ...emailPayload, MessageID: 'msg-other', ToFull: [{ Email: 'nobody-000000@in.test' }] }) });
    assert.strictEqual(er.status, 200);
    assert.strictEqual((await er.json()).dropped, 'unknown recipient');

    // bob doesn't see alice's email article
    r = await api('GET', `/api/articles/${emailArt}`, undefined, BOB);
    assert.strictEqual(r.status, 404, "email article is private to alice");

    // ---- reparse a mis-parsed article ------------------------------------
    // Save a sparse newsletter, then reparse it. The raw email is kept as the
    // source; the (mock) LLM returns a fuller body for the "too short" hint.
    er = await fetch(BASE + '/api/inbound-email?secret=whsec-test', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        From: 'writer@newsletter.example', FromFull: { Email: 'writer@newsletter.example', Name: 'NL' },
        ToFull: [{ Email: aliceEmail }], Subject: 'Sparse issue', MessageID: 'msg-sparse-1',
        HtmlBody: '<div>tiny</div>', TextBody: 'tiny',
      }),
    });
    const sparseId = (await er.json()).id;
    // "View original" returns the raw email source we captured at save time.
    r = await api('GET', `/api/articles/${sparseId}/source`);
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.kind, 'email', 'source kind is email');
    assert.ok((r.body.source || '').includes('tiny'), 'raw email source available');
    // Reparse with a "too short" hint — heuristic can't improve a stub, so it
    // escalates to the LLM, which fills in a real body.
    r = await api('POST', `/api/articles/${sparseId}/reparse`, { hint: 'too-short' });
    assert.strictEqual(r.status, 200);
    assert.strictEqual(r.body.ok, true, 'reparse succeeded');
    assert.strictEqual(r.body.method, 'llm', 'reparse escalated to the LLM');
    assert.ok(r.body.article.html.includes('rescued article body'), 'reparse replaced the body');
    await api('DELETE', `/api/articles/${sparseId}`);

    await api('DELETE', `/api/articles/${emailArt}`);

    // ---- export + apk hosting --------------------------------------------
    res = await fetch(BASE + '/api/export.json', { headers: HEADERS });
    assert.strictEqual(res.status, 200);
    assert.ok((res.headers.get('content-disposition') || '').includes('earmark-export.json'));
    const exported = await res.json();
    assert.strictEqual(exported.username, 'alice');
    assert.ok(exported.articles.length >= 3, 'export contains all articles');
    assert.ok(exported.articles.some((a) => typeof a.html === 'string' && a.html.length > 0), 'export includes article html');
    assert.ok(Array.isArray(exported.highlights) && exported.highlights.length >= 1, 'export includes highlights');

    const fakeApk = Buffer.from('PK-not-really-an-apk-' + 'x'.repeat(100));
    res = await fetch(BASE + '/api/app.apk?versionName=9.9&versionCode=99', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}` },
      body: fakeApk,
    });
    assert.strictEqual(res.status, 201, 'apk upload accepted');
    r = await api('GET', '/api/app-version');
    assert.strictEqual(r.body.versionName, '9.9');
    assert.strictEqual(r.body.versionCode, 99, 'app-version reports uploaded metadata');
    res = await fetch(BASE + '/app.apk', { headers: { Cookie: aliceCookie2 } });
    assert.strictEqual(res.status, 200);
    assert.strictEqual(res.headers.get('content-type'), 'application/vnd.android.package-archive');
    assert.strictEqual(Buffer.from(await res.arrayBuffer()).toString(), fakeApk.toString(), 'apk round-trips');
    res = await fetch(BASE + '/app.apk', { redirect: 'manual' });
    assert.strictEqual(res.status, 303, 'apk download requires login');

    // named side-APKs (e.g. TTS engines)
    res = await fetch(BASE + '/api/apk/test-engine', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}` },
      body: Buffer.from('PK-side-apk'),
    });
    assert.strictEqual(res.status, 201, 'named apk upload accepted');
    res = await fetch(BASE + '/apk/test-engine', { headers: { Cookie: aliceCookie2 } });
    assert.strictEqual(res.status, 200);
    assert.strictEqual(Buffer.from(await res.arrayBuffer()).toString(), 'PK-side-apk', 'named apk round-trips');
    r = await api('GET', '/api/app-version?app=test-engine');
    assert.strictEqual(r.status, 404, 'a named apk uploaded without a version has none');
    // A second app (the podcast app) keeps its own version, apart from the main one.
    res = await fetch(BASE + '/api/apk/podcasts?versionName=1.0&versionCode=3', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}` },
      body: Buffer.from('PK-podcasts'),
    });
    assert.strictEqual(res.status, 201);
    r = await api('GET', '/api/app-version?app=podcasts');
    assert.strictEqual(r.body.versionCode, 3, 'named app reports its own version');
    r = await api('GET', '/api/app-version');
    assert.strictEqual(r.body.versionCode, 99, 'main app version untouched by a named upload');
    res = await fetch(BASE + '/api/apk/Bad Name!', {
      method: 'POST',
      headers: { Authorization: `Bearer ${TOKEN}` },
      body: Buffer.from('x'),
    });
    assert.strictEqual(res.status, 400, 'invalid apk name rejected');

    // ---- highlight an arbitrary page (extension "save selection") --------
    // No page capture involved: the quote arrives with only a URL, and the
    // server keeps a stub article for pages it has never seen.
    const quotedUrl = `http://127.0.0.1:${MOCK_PAGE_PORT}/quoted`;
    r = await api('POST', '/api/highlights', {
      url: quotedUrl, title: 'A Page I Was Reading',
      text: 'The first thing worth keeping.', clientId: 'sel-uuid-1',
    });
    assert.strictEqual(r.status, 201, 'highlight saved against a bare URL');
    assert.ok(r.body.createdArticle, 'an unsaved page gets a stub article');
    const stubId = r.body.articleId;
    const stubHlId = r.body.id;

    r = await api('GET', `/api/articles/${stubId}`);
    assert.strictEqual(r.body.archived, true, 'the stub is filed away, not queued to read');
    assert.strictEqual(r.body.title, 'A Page I Was Reading');
    assert.ok(r.body.html.includes('The first thing worth keeping.'), 'stub body is the quote');

    // idempotent re-post by clientId — and no second stub left behind
    r = await api('POST', '/api/highlights', {
      url: quotedUrl, text: 'The first thing worth keeping.', clientId: 'sel-uuid-1',
    });
    assert.strictEqual(r.body.id, stubHlId, 'clientId dedupes URL highlights');

    // a second quote from the same page joins the same article
    r = await api('POST', '/api/highlights', {
      url: quotedUrl, text: 'And a second thing.', note: 'why it matters',
    });
    assert.strictEqual(r.status, 201);
    assert.strictEqual(r.body.articleId, stubId, 'same page, same article');
    assert.strictEqual(r.body.createdArticle, false);
    r = await api('GET', `/api/articles/${stubId}/highlights`);
    assert.strictEqual(r.body.highlights.length, 2, 'both quotes kept');
    r = await api('GET', `/api/articles/${stubId}`);
    assert.ok(r.body.html.includes('And a second thing.'), 'stub body grows with each quote');
    assert.ok(r.body.html.includes('why it matters'), 'the note is in the body too');
    assert.ok((r.body.textContent || '').includes('second thing'), 'quotes are searchable');
    r = await api('GET', '/api/articles?q=keeping&includeArchived=1');
    assert.ok(r.body.articles.some((a) => a.id === stubId), 'stub found by quote text');

    // ---- related highlights (web reader "Related" panel) -------------------
    const mkArticle = async (url, title, text) =>
      (await api('POST', '/api/articles', { url, title, html: `<p>${text}</p>`, textContent: text })).body.id;
    const timberText = 'Mass timber towers use cross-laminated timber panels. Engineers say laminated timber '
      + 'sways less than expected, and timber construction cuts embodied carbon. ';
    const relSrc = await mkArticle('https://example.com/rel-src', 'Why timber towers sway', timberText.repeat(3));
    const relHit = await mkArticle('https://example.com/rel-hit', 'Building with cross-laminated timber',
      'A report on laminated timber panels and fire. '.repeat(4) + 'Timber construction is growing.');
    await api('POST', '/api/highlights', { url: 'https://example.com/rel-hit', text: 'Cross-laminated timber panels resist fire better than expected.' });
    const relMiss = await mkArticle('https://example.com/rel-miss', 'Sourdough at home',
      'Sourdough starter fermentation needs flour, water and patience. '.repeat(4));
    await api('POST', '/api/highlights', { url: 'https://example.com/rel-miss', text: 'The starter needs feeding twice a day.' });
    const relPlain = await mkArticle('https://example.com/rel-unhighlighted', 'Timber towers again', timberText.repeat(2));
    r = await api('GET', `/api/articles/${relSrc}/related`);
    assert.strictEqual(r.status, 200, 'related endpoint answers');
    const relIds = r.body.articles.map((x) => x.id);
    assert.ok(relIds.includes(relHit), 'a highlighted article on the same subject is related');
    assert.ok(!relIds.includes(relMiss), 'an off-topic highlighted article is not');
    assert.ok(!relIds.includes(relPlain), 'articles without highlights are not offered');
    assert.ok(!relIds.includes(relSrc), 'nor is the article itself');
    const relFound = r.body.articles.find((x) => x.id === relHit);
    assert.strictEqual(relFound.highlightCount, 1);
    assert.ok(relFound.matched.length >= 2 && relFound.matched.includes('timber'), 'says which words it shares');
    assert.ok(/resist fire/.test(relFound.snippets[0].text), 'the matching highlight comes along');
    assert.ok(r.body.terms.includes('timber'), 'the terms that drove the match are returned');
    r = await api('GET', '/api/articles/no-such-article/related');
    assert.strictEqual(r.status, 404, 'unknown article');
    for (const id of [relSrc, relHit, relMiss, relPlain]) await api('DELETE', `/api/articles/${id}`);
    console.log('  Related highlights ✔');

    r = await api('POST', '/api/highlights', { url: quotedUrl, text: '   ' });
    assert.strictEqual(r.status, 400, 'empty selection rejected');
    r = await api('POST', '/api/highlights', { url: 'not a url', text: 'hi' });
    assert.strictEqual(r.status, 400, 'non-URL rejected');

    // saving the page for real later takes the stub over: same article, so the
    // quotes survive, and it comes back out of the archive.
    r = await api('POST', '/api/articles', {
      url: quotedUrl, title: 'A Page I Was Reading',
      html: '<p>The first thing worth keeping. And a second thing. Plus the rest of the page.</p>',
    });
    assert.strictEqual(r.body.id, stubId, 'full save reuses the stub article');
    assert.strictEqual(r.body.archived, false, 'and pulls it back into the inbox');
    r = await api('GET', `/api/articles/${stubId}`);
    assert.ok(r.body.html.includes('Plus the rest of the page.'), 'real content replaced the quotes');
    r = await api('GET', `/api/articles/${stubId}/highlights`);
    assert.strictEqual(r.body.highlights.length, 2, 'highlights survive the upgrade');
    // ...and a later quote no longer overwrites the page with quotes
    r = await api('POST', '/api/highlights', { url: quotedUrl, text: 'Plus the rest of the page.' });
    assert.strictEqual(r.status, 201);
    r = await api('GET', `/api/articles/${stubId}`);
    assert.ok(r.body.html.includes('Plus the rest of the page.'), 'article body left alone');
    assert.ok(!r.body.html.includes('<blockquote>'), 'no longer treated as a stub');

    // save-url on a stub fetches the page instead of claiming it is already saved
    const stubUrl2 = `http://127.0.0.1:${MOCK_PAGE_PORT}/quoted-2`;
    r = await api('POST', '/api/highlights', { url: stubUrl2, text: 'Just this line.' });
    const stubId2 = r.body.articleId;
    r = await api('POST', '/api/save-url', { url: stubUrl2 });
    assert.strictEqual(r.status, 200);
    assert.ok(!r.body.alreadySaved, 'a stub is not "already saved"');
    assert.strictEqual(r.body.id, stubId2, 'and keeps its id, so the quote stays attached');
    let stubFilled = null;
    for (let i = 0; i < 50; i++) {
      r = await api('GET', `/api/articles/${stubId2}`);
      if (r.body.title === 'Shared Page Title') { stubFilled = r.body; break; }
      await new Promise((res2) => setTimeout(res2, 100));
    }
    assert.ok(stubFilled, 'save-url filled the stub in the background');
    assert.strictEqual(stubFilled.archived, false, 'and unarchived it');
    r = await api('GET', `/api/articles/${stubId2}/highlights`);
    assert.strictEqual(r.body.highlights.length, 1, 'quote still attached after the fetch');

    await api('DELETE', `/api/articles/${stubId}`);
    await api('DELETE', `/api/articles/${stubId2}`);

    // ---- deletes (as alice, token auth still fine) ----------------------
    r = await api('DELETE', `/api/highlights/${hlId}`);
    assert.strictEqual(r.body.ok, true);
    r = await api('DELETE', `/api/highlights/${hlId}`);
    assert.strictEqual(r.status, 404);

    r = await api('DELETE', `/api/articles/${articleId}`);
    assert.strictEqual(r.body.ok, true);
    r = await api('GET', `/api/articles/${articleId}`);
    assert.strictEqual(r.status, 404);

    console.log('All server tests passed ✔');
  } finally {
    mockLlm.close();
    mockTts.close();
    mockStt.close();
    mockPage.close();
    const exited = new Promise((resolve) => proc.on('exit', resolve));
    proc.kill('SIGTERM');
    await exited;
    try { fs.rmSync(DATA_DIR, { recursive: true, force: true }); }
    catch { /* windows can hold the db file briefly after exit */ }
  }
}

/** Topic cards and topic search (topics.js) against an in-process store and a
 *  mock Anthropic API: cards are written per highlighted article, the search
 *  sees them as catalogue lines, invented ids are dropped, strong matches
 *  rank above partial ones, and an unchanged library is answered from cache. */
async function testTopics() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'readlater-topics-'));
  const requests = [];
  const mock = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const b = JSON.parse(body);
      const system = Array.isArray(b.system) ? b.system.map((x) => x.text).join('\n') : b.system;
      let out;
      if (system.startsWith('You catalogue') || system.includes('Catalogue:')) requests.push(b);
      if (system.startsWith('You catalogue')) {
        const polish = /Partitions/.test(b.messages[0].content);
        out = polish
          ? { summary: 'The partitions of Poland.', subjects: ['history', 'partitions of Poland'], places: ['Poland', 'Eastern Europe'], from: 1795, to: 1772 }
          : { summary: 'Sourdough baking.', subjects: ['baking'], places: [], from: null, to: null };
      } else if (!system.includes('Catalogue:')) {
        // Another test's LLM call running concurrently in this process.
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ id: 'msg_o', type: 'message', role: 'assistant', model: b.model,
          content: [{ type: 'text', text: 'NONE' }], stop_reason: 'end_turn', stop_sequence: null,
          usage: { input_tokens: 1, output_tokens: 1 } }));
      } else {
        const ids = [...system.matchAll(/^#(\d+) \| ([^|]*)\|/gm)];
        const pl = ids.find((m) => /Partitions/.test(m[2]));
        out = { matches: [{ id: 999999, fit: 'strong', why: 'invented' },
          { id: Number(ids[0][1]) === Number(pl[1]) ? Number(ids[1][1]) : Number(ids[0][1]), fit: 'partial', why: 'side theme' },
          { id: Number(pl[1]), fit: 'strong', why: 'Poland, 1772–1795' }] };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ id: 'msg_t', type: 'message', role: 'assistant', model: b.model,
        content: [{ type: 'thinking', thinking: '', signature: 'x' }, { type: 'text', text: JSON.stringify(out) }],
        stop_reason: 'end_turn', stop_sequence: null, usage: { input_tokens: 10, output_tokens: 10 } }));
    });
  });
  await new Promise((r) => mock.listen(0, '127.0.0.1', r));
  const saved = { key: process.env.ANTHROPIC_API_KEY, url: process.env.ANTHROPIC_BASE_URL };
  process.env.ANTHROPIC_API_KEY = 'sk-ant-test-not-real';
  process.env.ANTHROPIC_BASE_URL = `http://127.0.0.1:${mock.address().port}`;
  const store = require('./db').open(dir);
  try {
    const topics = require('./topics');
    const now = Date.now();
    const art = (id, title) => store.insertArticle({ id, userId: 'u1', url: `https://ex.com/${id}`, savedAt: now,
      archived: false, favorite: false, readParagraph: 0, byline: null, siteName: null, excerpt: null,
      title, html: `<p>${title} body text.</p>`, updatedAt: now });
    art('t1', 'The Partitions of Poland'); art('t2', 'Bread at home'); art('t3', 'Never highlighted');
    store.insertHighlight({ id: 'h1', userId: 'u1', clientId: null, note: null, paragraphIndex: null, articleId: 't1', text: 'Prussia, Russia and Austria divided the Commonwealth.', createdAt: now });
    store.insertHighlight({ id: 'h2', userId: 'u1', clientId: null, note: null, paragraphIndex: null, articleId: 't2', text: 'Feed the starter twice a day.', createdAt: now });

    assert.strictEqual(await topics.cardBatch(store), 2, 'one card per highlighted article');
    assert.strictEqual(store.topicPending(10).length, 0, 'nothing left pending');
    assert.strictEqual(requests.length, 2);
    assert.strictEqual(requests[0].model, 'claude-haiku-5-5');
    assert.strictEqual(requests[0].output_config.format.type, 'json_schema', 'cards use structured output');
    const cards = store.topicCards('u1');
    const pol = JSON.parse(cards.find((c) => c.articleId === 't1').card);
    assert.deepStrictEqual([pol.from, pol.to], [1772, 1795], 'reversed year span is put in order');
    assert.match(topics.catalogueLine(1, pol), /^#1 \| The Partitions of Poland \| - \| 1772–1795 \| Poland; Eastern Europe \|/);

    let found = await topics.search(store, 'u1', 'eastern European history before 1900');
    assert.strictEqual(requests.length, 3, 'one shard, one search request');
    assert.strictEqual(requests[2].system[1].cache_control.type, 'ephemeral', 'catalogue is prompt-cached');
    assert.deepStrictEqual(found.results.map((r) => [r.articleId, r.fit]), [['t1', 'strong'], ['t2', 'partial']],
      'invented id dropped, strong ranked above partial');
    assert.strictEqual(found.searched, 2);
    found = await topics.search(store, 'u1', 'Eastern European history before 1900 ');
    assert.strictEqual(requests.length, 3, 'same query on an unchanged library comes from cache');

    store.insertHighlight({ id: 'h3', userId: 'u1', clientId: null, note: null, paragraphIndex: null, articleId: 't2', text: 'Salt last.', createdAt: now + 1 });
    assert.deepStrictEqual(store.topicPending(10).map((p) => p.articleId), ['t2'], 'a new highlight makes the card stale');

    // Shards split on size and keep card order.
    const many = Array.from({ length: 5000 }, (_, i) => ({ n: i + 1, card: { ...pol, summary: 'x'.repeat(80) } }));
    const shards = topics.shardsOf(many);
    assert.ok(shards.length >= 2 && shards.every((sh) => sh.join('\n').length <= 240000), 'shards stay under the size cap');
    assert.ok(shards[1][0].startsWith(`#${shards[0].length + 1} |`), 'shards continue in card order');
    console.log('  topic cards and topic search ✔');
  } finally {
    mock.close();
    process.env.ANTHROPIC_API_KEY = saved.key; process.env.ANTHROPIC_BASE_URL = saved.url;
    if (saved.key === undefined) delete process.env.ANTHROPIC_API_KEY;
    if (saved.url === undefined) delete process.env.ANTHROPIC_BASE_URL;
    store.close?.();
  }
}

/**
 * The Dockerfile lists source files by name, so adding a module and forgetting
 * to COPY it produces an image that crashes on boot with "Cannot find module".
 * That has happened twice; catch it here instead of in production.
 */
function checkDockerfileCopiesEveryModule() {
  const dockerfile = fs.readFileSync(path.join(__dirname, 'Dockerfile'), 'utf8');
  const copied = new Set(
    dockerfile.split('\n')
      .filter((l) => l.startsWith('COPY '))
      .flatMap((l) => l.match(/[\w.-]+\.js/g) || [])
  );

  const required = new Set();
  for (const f of [...copied].filter((f) => fs.existsSync(path.join(__dirname, f)))) {
    const src = fs.readFileSync(path.join(__dirname, f), 'utf8');
    for (const m of src.matchAll(/require\(['"]\.\/([\w.-]+)['"]\)/g)) required.add(`${m[1]}.js`);
  }

  const missing = [...required].filter((m) => !copied.has(m));
  assert.deepStrictEqual(missing, [], `Dockerfile does not COPY: ${missing.join(', ')}`);
  console.log(`  Dockerfile copies all ${required.size} required modules ✔`);
}

/** Email HTML normalization: newsletter soup → clean, deduped paragraphs. */
function testEmailNormalization() {
  const { emailToCleanHtml, emailToBlocks } = require('./email');

  // A table/div/font-wrapped newsletter with <br> splits, a script + inline
  // handler, a hero image, and one paragraph duplicated (as real newsletters do
  // with titles/subheaders/captions).
  const html = `
    <table><tr><td><center>
      <img src="https://img.example/hero.jpg" alt="A caption">
      <h1>The Big Headline</h1>
      <div><font>First sentence of the intro.<br><br>Second, separate thought here.</font></div>
      <p>A distinct standalone paragraph that is clearly long enough to count.</p>
      <p>A distinct standalone paragraph that is clearly long enough to count.</p>
      <script>track()</script>
      <p onclick="evil()">And a closing paragraph after the duplicate one.</p>
      <ul><li>list item one is here</li></ul>
    </center></td></tr></table>`;

  const out = emailToCleanHtml(html);
  const pCount = (out.match(/<p>/g) || []).length;
  assert.ok(pCount >= 4, `newsletter splits into paragraphs (got ${pCount})`);
  assert.ok(!/script|track\(/.test(out), 'script stripped');
  assert.ok(!/onclick|evil/.test(out), 'inline handler stripped');
  assert.ok(/<h2>The Big Headline<\/h2>/.test(out), 'heading preserved as h2');
  assert.ok(/hero\.jpg/.test(out), 'content image preserved');
  assert.ok(/<ul>\s*<li>list item one/.test(out), 'list preserved');
  assert.ok(/Second, separate thought/.test(out), 'double <br> splits a paragraph');
  const dupCount = (out.match(/A distinct standalone paragraph/g) || []).length;
  assert.strictEqual(dupCount, 1, 'duplicate long paragraph dropped, first kept');

  // Short repeated lines are NOT deduped (they're often meant to repeat).
  const shorty = emailToCleanHtml('<p>Read more</p><div>filler text goes here</div><p>Read more</p>');
  assert.strictEqual((shorty.match(/Read more/g) || []).length, 2, 'short repeats kept');

  // A body with no block tags at all still segments on <br>.
  const brOnly = emailToBlocks('Line one here<br><br>Line two here');
  assert.strictEqual(brOnly.length, 2, 'bare <br><br> body yields two blocks');

  // Empty / junk input yields no blocks (caller falls back).
  assert.strictEqual(emailToCleanHtml('   '), '', 'blank input yields empty');

  console.log('  Email normalization + dedup ✔');
}

/** Reparse engine: the cheap (heuristic) paths and the direction guard.
 *
 *  The LLM branch is deliberately disabled here by clearing ANTHROPIC_API_KEY —
 *  a developer's real key is usually in the ambient environment, and without this
 *  these tests fire real, billable API calls and their outcome depends on the
 *  account's credit balance. LLM escalation is covered against a mock by the
 *  reparse endpoint test in main(). */
async function testReparseEngine() {
  const realKey = process.env.ANTHROPIC_API_KEY;
  delete process.env.ANTHROPIC_API_KEY;
  try {
    await reparseEngineChecks();
  } finally {
    if (realKey !== undefined) process.env.ANTHROPIC_API_KEY = realKey;
  }
}

async function reparseEngineChecks() {
  const { reparse } = require('./reparse');
  const page = '<html><body><nav>menu menu menu</nav><article><h1>Real Title</h1>'
    + '<p>' + 'Solid article sentence number here. '.repeat(30) + '</p>'
    + '</article><footer>site footer junk</footer></body></html>';

  // "too long": pretend the current parse was huge; Readability trims to the
  // article body and that counts as a fix (no LLM needed).
  const fixed = await reparse({
    url: 'https://x.example/a', title: 't', hint: 'too-long',
    sourceHtml: page, currentTextLen: 100000, fetchUrl: null,
  });
  assert.ok(fixed.ok && fixed.method === 'readability', 'heuristic reparse extracts the article');
  assert.ok(/Solid article sentence/.test(fixed.article.html), 'reparsed html carries the body');

  // No stored source and no fetcher → a clean, reported failure (no throw).
  const none = await reparse({
    url: 'email:x', title: 't', hint: 'other', sourceHtml: '', currentTextLen: 0, fetchUrl: null,
  });
  assert.ok(!none.ok && none.reason === 'no-source', 'missing source reported, not thrown');

  // REGRESSION: "too short" must never hand back something shorter. Here the
  // current parse is already longer than anything the source can yield, so the
  // only correct answer is to change nothing.
  const shorter = await reparse({
    url: 'https://x.example/a', title: 't', hint: 'too-short',
    sourceHtml: page, currentTextLen: 100000, fetchUrl: null,
  });
  assert.ok(!shorter.ok, '"too short" refuses a shorter parse');
  assert.strictEqual(shorter.reason, 'no-improvement', 'reports no-improvement rather than regressing');

  // ...and symmetrically, "too long" must not hand back something longer.
  const longer = await reparse({
    url: 'https://x.example/a', title: 't', hint: 'too-long',
    sourceHtml: page, currentTextLen: 10, fetchUrl: null,
  });
  assert.ok(!longer.ok, '"too long" refuses a longer parse');

  // An email reparse uses the newsletter restructurer, not Readability.
  const emailSrc = '<table><tr><td>' +
    Array.from({ length: 12 }, (_, i) => `<p>Newsletter paragraph number ${i} with enough words to count as real prose here.</p>`).join('') +
    '</td></tr></table>';
  const mail = await reparse({
    url: 'email:<abc@x>', title: 'NL', hint: 'too-short',
    sourceHtml: emailSrc, currentTextLen: 20, fetchUrl: null,
  });
  assert.ok(mail.ok && mail.method === 'email-structure', 'email reparse uses the email restructurer');
  assert.ok((mail.article.html.match(/<p>/g) || []).length >= 10, 'email reparse yields real paragraphs');

  console.log('  Reparse engine (direction guard + email + no-source) ✔');
}

/** Economist articles end at a black square; nothing after it is the article. */
/** YouTube videos saved as transcripts (youtube.js) — the offline parts. */
function testYouTube() {
  const { videoIdOf, parseCaptions, captionsToParagraphs, pickTrack, PARA_MAX_WORDS } = require('./youtube');
  for (const [u, id] of [
    ['https://www.youtube.com/watch?v=ARQnf7wLRiA&t=29', 'ARQnf7wLRiA'],
    ['https://m.youtube.com/watch?feature=share&v=9JWnxEk__8k', '9JWnxEk__8k'],
    ['https://youtu.be/9JWnxEk__8k?si=abc', '9JWnxEk__8k'],
    ['https://www.youtube.com/shorts/ARQnf7wLRiA', 'ARQnf7wLRiA'],
    ['https://www.youtube.com/live/ARQnf7wLRiA?feature=x', 'ARQnf7wLRiA'],
    ['https://www.youtube.com/channel/UC123', ''],
    ['https://www.youtube.com/watch?v=short', ''],
    ['https://notyoutube.com/watch?v=ARQnf7wLRiA', ''],
    ['not a url', ''],
  ]) assert.strictEqual(videoIdOf(u), id, u);

  const segs = parseCaptions('<?xml version="1.0"?><transcript>'
    + '<text start="0.8" dur="3">There&amp;#39;s a lot &amp;amp; more</text>'
    + '<text start="2" dur="1">[Music]</text>'
    + '<text start="3.5" dur="2">in\nthis one.</text></transcript>');
  assert.deepStrictEqual(segs, [{ start: 0.8, text: "There's a lot & more" }, { start: 3.5, text: 'in this one.' }],
    'double-escaped entities decoded, sound tags dropped');

  const line = (i, end) => ({ start: i * 2, text: `word ${'w '.repeat(8)}line${end}` }); // 11 words
  const sentences = Array.from({ length: 20 }, (_, i) => line(i, i % 3 === 2 ? '.' : ''));
  const paras = captionsToParagraphs(sentences);
  assert.ok(paras.length >= 2 && paras.every((p) => p.endsWith('.') || p === paras[paras.length - 1]),
    'paragraphs end at sentence ends');
  const unpunctuated = captionsToParagraphs(Array.from({ length: 60 }, (_, i) => line(i, '')));
  assert.ok(unpunctuated.length >= 3, 'auto captions with no punctuation still get broken up');
  assert.ok(unpunctuated.every((p) => p.split(' ').length <= PARA_MAX_WORDS + 11), 'no paragraph runs on');

  assert.strictEqual(pickTrack([{ languageCode: 'de' }, { languageCode: 'en', kind: 'asr' }, { languageCode: 'en-GB' }]).languageCode,
    'en-GB', "the uploader's English beats auto captions");
  assert.strictEqual(pickTrack([{ languageCode: 'de', kind: 'asr' }, { languageCode: 'en', kind: 'asr' }]).languageCode, 'en');
  assert.strictEqual(pickTrack([]), null);
  console.log('  YouTube transcripts (parsing) ✔');
}

/** Runs as MIT Press's open-access PDFs lay them out: words cut at hyphenation
 *  points, each continuation starting with a space set flush against the
 *  previous run. Positions and widths are from the Atari 8-bit book. */
function testPdfRunJoining() {
  const { runsToLines } = require('./pdf');
  const run = (str, x, w, y = 414.1, font = 'f1') =>
    ({ str, width: w, height: 8, fontName: font, transform: [8, 0, 0, 8, x, y] });
  const lines = runsToLines([
    run('77 Mas', 60, 26.51), run(' sa', 86.51, 7.33), run(' chu', 93.84, 14.03),
    run(' setts Ave', 107.87, 32.34), run(' nue', 140.21, 14.11),
    run('mitpress', 60, 31.42, 402), run(' .', 91.42, 2.3, 402), run(' mit', 93.71, 13.01, 402),
    // a real space: its own run, or a visible gap, or a change of font
    run('The', 60, 13.1, 390), run(' ', 73.1, 0.3, 390), run('Future', 75.4, 25, 390),
    run('Was', 104, 14, 390), run(' Here', 118, 20, 390, 'f2'),
  ]);
  assert.deepStrictEqual(lines.map((l) => l.text),
    ['77 Massachusetts Avenue', 'mitpress.mit', 'The Future Was Here']);
  console.log('PDF hyphenation-point runs join into whole words: OK');

  // Superscript note references (MIT Press's Teaching Reactors: 9pt body,
  // 5.4pt marks raised 4pt) are dropped, not turned into lines of their own.
  const r9 = (str, x, w, y, size = 9) =>
    ({ str, width: w, height: size, fontName: 'f2', transform: [size, 0, 0, size, x, y] });
  const noted = runsToLines([
    r9('been experiments with uranium.”', 60, 116), r9('116', 176.5, 8.5, 573.4, 5.4),
    r9(' Of those elite colleges, only Columbia', 185, 180),
    r9('and MIT possessed reactors.', 60, 120, 555.4),
    // a full-size number on the line is text, not a mark
    r9('in 1958', 60, 30, 541.4), r9('42', 92, 8, 545.4),
  ].map((it) => (it.transform[5] = it.transform[5] || 569.4, it)));
  assert.deepStrictEqual(noted.map((l) => l.text),
    ['been experiments with uranium.” Of those elite colleges, only Columbia',
      'and MIT possessed reactors.', 'in 1958', '42']);
  console.log('PDF note reference marks dropped: OK');
}

function testPdfPageFurniture() {
  const { cleanPdfParagraphs } = require('./pdf');
  const stamp = 'This is a portion of the eBook at doi:10.7551/mitpress/15504.001.0001';
  const dl = (n) => `Downloaded from direct.mit.edu/books/oa-monograph/chapter-pdf/2640256/c${n}.pdf by guest on 23 November 2026`;
  const paras = [
    'Meet the Family',
    `The difference between the 400 and 800 1 Do You Need a Computer at Home? ${stamp}`, dl(1), '10 Chapter 1',
    'may be interpreted as a marketing strategy.',
    `Photo by Bilby, no changes made. ${stamp}`, dl(2), 'Do You Need a Computer at Home? 11',
    'A new paragraph after the break.',
    `It was literally a list of resolutions that are, ${stamp}`, dl(3), '12 Chapter 1',
    'Layer by layer.',
    '10 GRAPHICS 3', '20 COLOR 1',
    `Another page. ${stamp}`, dl(4), 'Do You Need a Computer at Home? 13',
    `The end. ${stamp}`, dl(5), '14 Chapter 1', 'Do You Need a Computer at Home? 15',
    'This is a section of doi:10.7551/mitpress/15504.001.0001',
  ];
  const { paras: out, map } = cleanPdfParagraphs(paras);
  assert.deepStrictEqual(out, [
    'Meet the Family',
    'The difference between the 400 and 800 may be interpreted as a marketing strategy.',
    'Photo by Bilby, no changes made.',
    'A new paragraph after the break.',
    'It was literally a list of resolutions that are, Layer by layer.',
    '10 GRAPHICS 3', '20 COLOR 1',
    'Another page.',
    'The end.',
  ], 'stamps and running heads dropped, page-split sentences rejoined');
  assert.strictEqual(map.length, paras.length);
  assert.strictEqual(map[4], 1, 'continuation maps onto the rejoined paragraph');
  assert.strictEqual(map[8], 3);
  assert.strictEqual(map[13], 5, 'code lines kept in place');
  const col = cleanPdfParagraphs([
    'Body text.', 'Figure 2. Photo, Creative Commons Attribution license.', 'More body.',
    'At the End of the Rainbow', 'By: Paweł Grabarczyk',
    'Citation: At the End of the Rainbow By: DOI: ISBN (electronic): Publisher: Published: Paweł Grabarczyk',
    'The MIT Press 2026 10.7551/mitpress/15504.001.0001 9780262055093',
    '© 2026 Massachusetts Institute of Technology',
    'This work is subject to a Creative Commons CC- BY- NC- ND license.',
    'ISBN: 978-0-262-05469-0',
    'EU Authorised Representative: Easy Access System Europe | Email: x MIT Press Direct',
  ]);
  assert.deepStrictEqual(col.paras, ['Body text.', 'Figure 2. Photo, Creative Commons Attribution license.', 'More body.'],
    'MIT Press Direct colophon dropped');
  assert.strictEqual(col.map[10], 2);
  const { reanchor } = require('./pdf');
  const oldP = ['Title', 'First para. Second para starts here and goes on. Third para is here too.', 'Last one-para.'];
  const newP = ['Title', 'First para.', 'Second para starts here and goes on.', 'Third para is here too.', 'Last one para.'];
  const r = reanchor(oldP, newP);
  assert.strictEqual(r.para(0), 0);
  assert.strictEqual(r.para(1), 1, 'old paragraph maps to where its opening words now are');
  assert.strictEqual(r.para(2), 4, 'hyphen/space differences ignored');
  assert.strictEqual(r.text('Third para is here', 1), 3, 'highlight follows its text');
  assert.strictEqual(r.text('nowhere to be found', 2), 4, 'falls back to its paragraph');

  // A book's trailing endnotes/bibliography/index go; notes followed by more
  // prose (per-chapter notes) stay.
  const prose = (i) => `Paragraph ${i} of the story, long enough to read as prose. `.repeat(4);
  const book = [...Array.from({ length: 20 }, (_, i) => prose(i)),
    'Chapter Notes 1. Alex Smith, “Historical Interlude,”',
    ...Array.from({ length: 30 }, (_, i) => `${i + 2}. Play Meter, May 19${70 + i}, ${i + 3}.`)];
  const cut = cleanPdfParagraphs(book);
  assert.strictEqual(cut.paras.length, 20, 'endnotes cut');
  assert.strictEqual(cut.map[book.length - 1], 19, 'positions in the notes fall back to the last prose');
  const perChapter = [...book, ...Array.from({ length: 40 }, (_, i) => prose(i + 100))];
  assert.strictEqual(cleanPdfParagraphs(perChapter).paras.length, perChapter.length, 'notes with prose after them stay');
  console.log('PDF page furniture ✔');
}

/** Page furniture found by where it stands on the page and how it behaves from
 *  one page to the next (dropFurniture), before paragraphs are built. */
function testPdfPageLayout() {
  const { pagesToParagraphs, uprightRuns } = require('./pdf');
  const L = (text, y, size = 11, x = 60) => ({ text, y, x, end: x + (text.length > 40 ? 310 : text.length * 5), height: size, size, textSize: size });
  const page = (...lines) => ({ lines, bottom: 0, top: 648 });
  const WORDS = ['', 'Ada', 'Bertrand', 'Clementine', 'Dmitri', 'Eleanora', 'Fitz', 'Guinevere', 'Hal'];
  const body = (n, last = `and page ${n} ends its last sentence properly right here.`) => [
    L(`${WORDS[n]} opens the page with a full line of ordinary text that`, 568),
    L(`goes on for a second line of the same length on ${WORDS[n]} and`, 554),
    L('then a third one, so there is a body column to be measured,', 540),
    L(last, 526)];
  const stamp = (n) => L(`Accessed from https://library.example.edu/x?p=${n} by a reader`, 6, 6, 3);
  const text = (pages) => pagesToParagraphs(pages).join('\n');

  // heads that alternate, a chapter title drawn last, folio at the foot of
  // the first page, a stamp nobody has a pattern for
  let out = pagesToParagraphs([
    page(...body(1), L('17', 30, 9, 200), L('A Chapter Title', 600, 16), stamp(1)),
    page(L('18 Chapter 1', 605, 9), ...body(2, 'and this one runs over the end of the page because the'), stamp(2)),
    page(L('A Chapter Title 19', 605, 9), L('sentence was too long to fit in the space that was left for it.', 568), ...body(3).slice(1), stamp(3)),
    page(L('20 Chapter 1', 605, 9), ...body(4), stamp(4)),
    page(L('A Chapter Title 21', 605, 9), ...body(5), stamp(5)),
  ]);
  assert.strictEqual(out[0], 'A Chapter Title', 'title drawn last is read first');
  assert.ok(!/Accessed from|Chapter 1|Title \d|\b(?:17|18|19|20|21)\b/.test(out.join('\n')), 'heads, folios and stamps gone');
  assert.ok(out.some((p) => p.includes('because the sentence was too long')), 'sentence rejoined over the page break');
  for (let n = 1; n <= 5; n++) if (n !== 3) assert.ok(out.some((p) => p.includes(`${WORDS[n]} opens`)), `page ${n} text kept`);

  // things that only look like furniture: numbered items opening each page, a
  // label that often stands where the text begins
  const items = text([1, 2, 3, 4, 5, 6, 7, 8].map((n) => page(
    n % 2 ? L(`${n}. A question`, 600) : n < 5 ? L('Prompt:', 600) : L(`Some other opening line ${'abcdefgh'[n]}`, 600), ...body(n))));
  for (const s of ['1. A question', '3. A question', '7. A question']) assert.ok(items.includes(s), `kept: ${s}`);
  const labels = text([1, 2, 3, 4, 5, 6, 7, 8].map((n) => page(
    L(n <= 3 ? 'Prompt:' : `Opening line ${'abcdefghi'[n]}`, 600), ...body(n))));
  assert.strictEqual(labels.match(/Prompt:/g).length, 3, 'recurring label at text height kept');

  // known stamps go even from a single page; sentences like them stay
  out = text([page(L('This content downloaded from 128.95.104.66 on Tue, 03 Mar 2026 10:00:00 UTC', 20, 8),
    L('All use subject to https://about.jstor.org/terms', 10, 8), ...body(1),
    L('Downloaded from the server, the file was then printed.', 300))]);
  assert.ok(!/jstor|128\.95/.test(out) && out.includes('Downloaded from the server'), 'JSTOR stamp dropped, prose kept');

  // footnotes go; a caption in the same small type stays
  const noted = text([
    page(...body(1), L('3', 92, 6), L('A note that would land mid-sentence.', 89, 9, 66)),
    page(...body(2), L('Figure 2. A caption in small type.', 89, 9))]);
  assert.ok(!noted.includes('A note that') && noted.includes('Figure 2. A caption'), 'footnote dropped, caption kept');

  // text running up the margin
  const it = (str, a, b) => ({ str, transform: [a, b, -b, a, 0, 0] });
  assert.deepStrictEqual(uprightRuns([it('Body text of the page', 10, 0), it('arXiv:2303.12712v5', 0, 20)]).map((i) => i.str),
    ['Body text of the page'], 'sideways stamp dropped');
  assert.strictEqual(uprightRuns([it('A whole table on its side', 0, 10), it('12', 9, 0)]).length, 2, 'sideways page kept');
  console.log('PDF heads, feet, stamps and footnotes by position ✔');
}

function testRepeatedBlocks() {
  const { applyRepeatedBlocks } = require('./skip');
  const cap = 'Caffé Toscana on 42nd Street is operating out of a sidewalk newsstand. <span>Photo: Anne Kadet</span>';
  const html = `<div><picture><img src="a.jpg"></picture><p>${cap}</p></div>` +
    `<div><img src="b.jpg"><div><p>
  ${cap}
</p></div></div>` +
    `<p>${cap}</p><p>The article starts here and goes on for a while.</p>` +
    '<p>Ha ha.</p><p>Ha ha.</p>' + // short: could be deliberate, kept
    '<ul><li><p>A list item long enough to count.</p></li></ul>' +
    '<p>A pull quote line that repeats later.</p><p>Body.</p><p>A pull quote line that repeats later.</p>';
  const r = applyRepeatedBlocks({ html, textContent: 'x' });
  assert.strictEqual(r.repeats, 2, 'two repeated captions dropped');
  assert.strictEqual(r.html.split('Caffé Toscana').length - 1, 1, 'caption kept once');
  assert.ok(r.html.includes('a.jpg') && r.html.includes('b.jpg'), 'images stay');
  assert.strictEqual(r.html.split('Ha ha.').length - 1, 2, 'short repeats kept');
  assert.ok(r.html.includes('A list item long enough'), 'an <li> is not a repeat of its own <p>');
  assert.strictEqual(r.html.split('pull quote').length - 1, 2, 'non-adjacent repeats kept');
  assert.strictEqual(r.textContent.split('Caffé Toscana').length - 1, 1, 'textContent deduped too');
  const same = { html: '<p>One paragraph here, long enough.</p><p>Another, different one.</p>' };
  assert.strictEqual(applyRepeatedBlocks(same).html, same.html, 'untouched when nothing repeats');
  console.log('  Repeated blocks (responsive captions) ✔');
}

function testEconomistEndMark() {
  const { applyDomainRules, isEconomist } = require('./skip');
  const html = '<div><p>Opening paragraph with real prose in it.</p>'
    + '<p>The last sentence of the piece ends here.■</p></div>'
    + '<div><h2>Explore more</h2><p>Subscribe to our newsletter.</p></div>';

  assert.ok(isEconomist('https://www.economist.com/leaders/2026/07/17/x'), 'matches economist.com');
  assert.ok(isEconomist('https://economist.com/x'), 'matches bare economist.com');
  assert.ok(!isEconomist('https://economist.com.evil.example/x'), 'does not match a lookalike domain');
  assert.ok(!isEconomist('https://nytimes.com/x'), 'does not match other publishers');

  const cut = applyDomainRules('https://www.economist.com/x', { html, textContent: 'x' });
  assert.ok(cut.truncated, 'truncates at the end mark');
  assert.ok(/last sentence of the piece/.test(cut.html), 'keeps the sentence carrying the mark');
  assert.ok(!/Explore more/.test(cut.html), 'drops trailing apparatus');
  assert.ok(!/Subscribe to our newsletter/.test(cut.html), 'drops the subscription pitch');

  // Guardrails: never truncate someone else's article, or one with no mark.
  assert.strictEqual(applyDomainRules('https://nytimes.com/x', { html }).truncated, false, 'other domains untouched');
  assert.strictEqual(
    applyDomainRules('https://www.economist.com/x', { html: '<p>No mark in this one.</p>' }).truncated,
    false, 'no mark means no truncation'
  );

  // A block that is only the mark carries no prose and goes too.
  const solo = applyDomainRules('https://www.economist.com/x', { html: '<p>Real prose.</p><p>■</p><p>Junk.</p>' });
  assert.ok(/Real prose/.test(solo.html) && !/Junk/.test(solo.html), 'solo mark: prose kept, junk dropped');

  console.log('  Economist end-of-article mark ✔');
}

/**
 * New Yorker cartoons interrupt a piece with a drawing, a caption and a
 * "Cartoon by" credit. All three go — but the paragraph of real article prose
 * before the cartoon must survive, which is the whole difficulty of the rule.
 */
function testNewYorkerCartoons() {
  const { applyNewYorkerCartoons, isNewYorker } = require('./skip');
  const NY = 'https://www.newyorker.com/magazine/2026/07/20/x';
  const run = (html) => applyNewYorkerCartoons(NY, { html, textContent: 'x' });

  assert.ok(isNewYorker('https://www.newyorker.com/magazine/2026/07/20/x'), 'matches newyorker.com');
  assert.ok(isNewYorker('https://newyorker.com/x'), 'matches bare newyorker.com');
  assert.ok(!isNewYorker('https://newyorker.com.evil.example/x'), 'does not match a lookalike domain');
  assert.ok(!isNewYorker('https://www.wired.com/x'), 'does not match a sibling Condé Nast title');

  // The common shape: the whole insert is one figure, caption and credit inside.
  const fig = run('<p>Before the cartoon.</p>'
    + '<figure><a href="x"></a>“It’s almost like they’re posing.”Cartoon by Michael Maslin</figure>'
    + '<p>After the cartoon.</p>');
  assert.strictEqual(fig.cartoons, 1, 'figure-wrapped insert is one cartoon');
  assert.ok(/Before the cartoon/.test(fig.html) && /After the cartoon/.test(fig.html), 'prose either side kept');
  assert.ok(!/posing|Michael Maslin/.test(fig.html), 'caption and credit both gone');

  // Caption and credit as separate paragraphs inside the figure (the shape the
  // reader renders as two stacked lines under the drawing).
  const split = run('<figure><p><span><img src="a.jpg"/></span></p>'
    + '<p>“The things I do so you people feel less alone.”</p>'
    + '<p><span>Cartoon by Farley Katz</span></p></figure><p>Real prose.</p>');
  assert.ok(!/feel less alone|Farley Katz/.test(split.html), 'both lines gone from a split figure');
  assert.ok(/Real prose/.test(split.html), 'article prose kept');

  // Flattened extraction: image, caption and credit as bare siblings.
  const flat = run('<p>The President’s public schedule went out at nine.</p><img src="a.jpg"/>'
    + '<p>“The things I do so you people feel less alone.”</p>'
    + '<p>Cartoon by Farley Katz</p><p>Rubenstein scoffed at the surprise.</p>');
  assert.strictEqual(flat.cartoons, 1, 'flattened insert still recognized');
  assert.ok(!/feel less alone|Farley Katz/.test(flat.html), 'bare caption and credit gone');
  assert.ok(/public schedule/.test(flat.html) && /Rubenstein scoffed/.test(flat.html), 'prose either side kept');

  // The trap, taken from a real article: short QUOTED prose immediately before a
  // cartoon. The drawing sits between it and the credit, which is what proves
  // the paragraph belongs to the article rather than to the cartoon.
  const trap = run('<p>“ ‘Perfect’ was my wedding song,” a young woman said.</p>'
    + '<figure><picture><img src="a.jpg"/></picture></figure><p>Cartoon by Justin Sheen</p>');
  assert.ok(!/Justin Sheen/.test(trap.html), 'bare credit removed');
  assert.ok(/wedding song/.test(trap.html), 'quoted prose before the drawing is NOT taken as a caption');

  // Caption and credit run together in a single paragraph.
  const inline = run('<figure><picture><img src="a.jpg"/></picture></figure>'
    + '<p>“Sir, did you order the special meal?” Cartoon by Peter Kuper</p><p>Then the jury spoke.</p>');
  assert.ok(!/special meal|Peter Kuper/.test(inline.html), 'inline caption+credit block removed whole');
  assert.ok(/Then the jury spoke/.test(inline.html), 'following prose kept');

  // Guardrails: prose that merely mentions a cartoon, and prose inside a figure.
  const mention = '<p>In 1998 a cartoon by Roz Chast ran in these pages, and readers wrote for months.</p>';
  assert.strictEqual(run(mention).cartoons, 0, 'lowercase mention in prose is not a credit');
  assert.ok(/Roz Chast/.test(run(mention).html), 'that paragraph is untouched');
  const prosy = run('<figure><figcaption>A long stretch of genuine editorial prose discussing the '
    + 'history of the form at length, far past any caption a cartoon would carry, noting a Cartoon by Someone.'
    + '</figcaption></figure>');
  assert.strictEqual(prosy.cartoons, 0, 'a figure carrying real prose is left alone');

  // A cartoon gallery leaves no empty list shell behind.
  const gallery = run('<p>Prose.</p><ul>'
    + '<li><figure><img src="a.jpg"/><figcaption>Cartoon by Edward Koren</figcaption></figure></li>'
    + '<li><figure><img src="b.jpg"/><figcaption>Cartoon by Edward Koren</figcaption></figure></li></ul>');
  assert.strictEqual(gallery.cartoons, 2, 'each gallery entry counts');
  assert.ok(!/<ul>|<li>/.test(gallery.html), 'the emptied list shell is cleaned up');

  // Other publishers and articles without cartoons are never rewritten.
  const wired = applyNewYorkerCartoons('https://www.wired.com/x',
    { html: '<figure>“C.”Cartoon by X Y</figure>', textContent: 'x' });
  assert.strictEqual(wired.cartoons, 0, 'other publishers untouched');
  assert.strictEqual(run('<p>An article with no cartoons at all in it.</p>').cartoons, 0, 'no credit, no change');

  console.log('  New Yorker cartoon inserts ✔');
}

/**
 * Condé Nast (New Yorker, Wired, …) split a body into sibling
 * `div.body__inner-container` chunks; Readability keeps only the top-scoring
 * one, dropping later chunks and the ♦ end mark. mergeChunkedBody hoists them
 * into the first so the whole article survives.
 */
function testChunkedBodyMerge() {
  const { parseHTML } = require('linkedom');
  const { mergeChunkedBody, extractReadable } = require('./extract');

  // Two chunks in separate wrappers, ad wedged between; ending + ♦ in chunk two.
  // Real prose (well past Readability's character threshold) so the end-to-end
  // extraction below produces an article rather than rejecting a thin fixture.
  const html = '<html><body><div class="page">'
    + '<div class="GridWrapper"><div class="body__inner-container">'
    + '<p>Opening paragraph one carries the real prose that anchors the piece and '
    + 'gives the extractor a substantial first chunk to lock onto and score highly.</p>'
    + '<p>The second paragraph keeps the argument moving with more sentences of '
    + 'ordinary editorial prose so that the container reads unmistakably as body copy.</p>'
    + '</div></div>'
    + '<div class="ad"><p>Sign up for our newsletter.</p></div>'
    + '<div class="GridWrapper"><div class="body__inner-container">'
    + '<p>The middle of the piece continues here across another few sentences, the '
    + 'kind of passage Readability would otherwise strand in a dropped sibling chunk.</p>'
    + '<p>The final paragraph brings the essay to its close and ends with the mark. ♦</p>'
    + '</div></div>'
    + '</div></body></html>';

  const { document } = parseHTML(html);
  mergeChunkedBody(document);
  const containers = document.querySelectorAll('div.body__inner-container');
  assert.strictEqual(containers.length, 1, 'chunks collapse into one container');
  const merged = containers[0].textContent;
  assert.ok(/Opening paragraph one/.test(merged), 'first chunk kept');
  assert.ok(/brings the essay to its close/.test(merged), 'last chunk hoisted in');
  assert.ok(/♦/.test(merged), 'the end-of-article mark survives');

  // A page with fewer than two such containers is left untouched.
  const single = parseHTML('<html><body><div class="body__inner-container"><p>Solo.</p></div></body></html>').document;
  mergeChunkedBody(single);
  assert.strictEqual(single.querySelectorAll('div.body__inner-container').length, 1, 'single container untouched');

  // End to end: the merged body extracts with the closing paragraph and its ♦
  // mark intact (rather than truncated at the first chunk).
  const article = extractReadable(html, 'https://www.newyorker.com/news/the-lede/x');
  assert.ok(article, 'chunked page still extracts an article');
  assert.ok(/brings the essay to its close/.test(article.textContent), 'final paragraph survives extraction');
  assert.ok(/♦/.test(article.textContent), 'the end-of-article mark survives extraction');

  console.log('  Condé Nast chunked-body merge ✔');
}

/**
 * Literary Review puts the reviewer in front of the headline in og:title
 * ("Stephen Smith - The Narcissist Test") and ships no author metadata, then
 * ends each page with a "Read more by <author>" list of that author's OTHER
 * pieces. Readability takes a byline from the first element whose class looks
 * like `byline|author|dateline`, so it was bylining every review with the
 * headline of a different review. All 19 saved LR articles were wrong this way.
 */
function testLiteraryReviewByline() {
  const { parseHTML } = require('linkedom');
  const { stripAuthorTrailers, splitBylineFromTitle, extractReadable } = require('./extract');

  const body = '<article><p>Jon Ronson has spent years chronicling the more improbable '
    + 'manifestations of what Philip Roth called the American berserk, and this book gathers '
    + 'the strangest of them into one sustained argument about modern credulity.</p>'
    + '<p>The middle of the review keeps going with several more sentences of ordinary '
    + 'critical prose, enough that Readability scores this container as the real body copy '
    + 'and returns an article rather than rejecting the fixture as too thin.</p>'
    + '<p>A closing paragraph brings the review to its end without ceremony.</p></article>';
  const trailer = '<section><header><span class="boldtitle">Read more by</span>'
    + '<h1>Stephen Smith</h1></header>'
    + '<article class="article-author-excerpt"><hgroup><h1>California Dreaming</h1></hgroup></article>'
    + '<article class="article-author-excerpt"><hgroup><h1>Heirs And Graces</h1></hgroup></article>'
    + '</section>';
  const page = '<html><head>'
    + '<title>The Castle by Jon Ronson - review by Stephen Smith</title>'
    + '<meta property="og:title" content="Stephen Smith - The Narcissist Test">'
    + '<meta property="og:site_name" content="Literary Review">'
    + '</head><body>' + body + trailer + '</body></html>';

  // The trailer is what supplies the bogus byline; it goes before Readability runs.
  const { document } = parseHTML(page);
  stripAuthorTrailers(document);
  assert.strictEqual(document.querySelectorAll('article.article-author-excerpt').length, 0,
    'author teasers removed');
  assert.ok(!/California Dreaming/.test(document.body.textContent), 'sibling headline gone from text');
  assert.ok(!/Read more by/.test(document.body.textContent), 'trailer heading gone from text');

  // End to end: reviewer becomes the byline, headline loses its "<author> - " prefix.
  const art = extractReadable(page, 'https://literaryreview.co.uk/the-narcissist-test');
  assert.ok(art, 'page still extracts an article');
  assert.strictEqual(art.title, 'The Narcissist Test', 'author prefix stripped from the title');
  assert.strictEqual(art.byline, 'Stephen Smith', 'reviewer used as the byline');
  assert.ok(/American berserk/.test(art.textContent), 'body survives the trailer removal');

  // The split needs the document title to name the same person. Without that
  // corroboration an ordinary dashed headline must survive untouched.
  const plain = parseHTML('<html><head><title>Reading List - 09/05/2026</title></head><body></body></html>');
  const kept = splitBylineFromTitle(plain.document, { title: 'Reading List - 09/05/2026', byline: null });
  assert.strictEqual(kept.title, 'Reading List - 09/05/2026', 'dashed title without a reviewer is left alone');
  assert.strictEqual(kept.byline, null, 'no byline invented');

  // Named reviewer, but the title does not start with that name: leave it.
  const other = parseHTML('<html><head><title>Some Book - review by Jane Doe</title></head><body></body></html>');
  const untouched = splitBylineFromTitle(other.document, { title: 'An Unrelated Headline', byline: 'Set Already' });
  assert.strictEqual(untouched.title, 'An Unrelated Headline', 'title kept when the prefix does not match');
  assert.strictEqual(untouched.byline, 'Set Already', 'existing byline kept');

  // A page with no such trailer must come through unchanged.
  const clean = parseHTML('<html><body><header><h1>A Normal Header</h1></header><p>Body.</p></body></html>');
  stripAuthorTrailers(clean.document);
  assert.ok(/A Normal Header/.test(clean.document.body.textContent), 'ordinary headers survive');

  console.log('  Literary Review title/byline ✔');
}

/**
 * A forwarded Substack post opens with the envelope Gmail put in the body, an
 * open-tracking pixel, the preheader's invisible padding, the banner, and then
 * the post's own title, author and date — so the title arrived three times
 * (page header, "Subject:", masthead) and the author twice before any article.
 * dedupeBlocks can't see it: these are short and differently worded.
 */
function testEmailPreambleTrim() {
  const { emailToCleanHtml, trimEmailPreamble, emailToBlocks } = require('./email');

  const title = 'Did Japan stop dreaming of androids?';
  const prose = 'Humanoid robots have been promised for decades and the promise keeps '
    + 'receding, which is the real subject here rather than any particular machine on '
    + 'any particular stage in any particular year of the long wait.';
  const raw = '<div>---------- Forwarded message ---------</div>'
    + '<div>From: Matt Alt from Pure Invention &lt;pureinvention@substack.com&gt;</div>'
    + '<div>Date: Tue, Aug 25, 2026, 8:18 PM</div>'
    + '<div>Subject: Did Japan stop dreaming of androids?</div>'
    + '<div>To: &lt;reader@example.com&gt;</div>'
    + '<img src="https://eotrx.substackcdn.com/o/9e88479e/p.gif?token=abc" alt="">'
    + '<div>\u034f \u00ad\u034f \u00ad\u034f \u00ad\u034f \u00ad\u034f \u00ad\u034f</div>'
    + '<img src="https://substackcdn.com/image/fetch/banner.png" alt="">'
    + '<h1>Did Japan stop dreaming of androids?</h1>'
    + '<div>Matt Alt</div>'
    + '<div>Aug 25</div>'
    + `<p>${prose}</p>`;

  const html = emailToCleanHtml(raw, { title });
  const text = html.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ');

  assert.ok(!/Forwarded message/i.test(text), 'forwarding rule dropped');
  assert.ok(!/\b(From|Subject|Date|To):/.test(text), 'envelope headers dropped');
  assert.ok(!/Did Japan stop dreaming/i.test(text), 'masthead title dropped (the page header has it)');
  assert.ok(!/Matt Alt/.test(text), 'masthead author dropped');
  assert.ok(!/Aug 25/.test(text), 'masthead date dropped');
  assert.ok(!/p\.gif/.test(html), 'tracking pixel dropped');
  assert.ok(!/\u034f|\u00ad/.test(text), 'preheader padding dropped');
  assert.ok(/promise keeps receding/.test(text), 'the article itself survives');
  assert.ok(/banner\.png/.test(html), 'real images survive');

  // The padding paragraph is not whitespace, so wordCount reads it as hundreds
  // of words. If the prose scan runs before it is dropped it stops there and
  // the masthead after it escapes trimming — the bug this guards.
  const blocks = emailToBlocks(raw);
  const padIdx = blocks.findIndex((b) => b.type !== 'img' && /\u034f/.test(b.text));
  assert.ok(padIdx > -1 && padIdx < blocks.findIndex((b) => b.type === 'h'),
    'fixture really does put padding before the masthead');

  // Nothing to trim: an ordinary message must come through whole.
  const plain = emailToCleanHtml(`<p>${prose}</p>`, { title: 'Unrelated' });
  assert.ok(/promise keeps receding/.test(plain), 'ordinary email kept');

  // Without a title every other rule still applies, and no title is invented.
  const noTitle = emailToCleanHtml(raw).replace(/<[^>]+>/g, ' ');
  assert.ok(!/Subject:/.test(noTitle), 'envelope still dropped with no title given');
  assert.ok(/Did Japan stop dreaming/i.test(noTitle), 'masthead kept when there is no title to match');

  // Only the preamble is in scope: a body line matching the title is left be.
  const late = emailToCleanHtml(`<p>${prose}</p><p>${title}</p>`, { title });
  assert.ok(/Did Japan stop dreaming/i.test(late), 'a match after the prose starts is untouched');

  console.log('  Email preamble/masthead trim ✔');
}

/** Titles like "Mr." are spelled out so TTS doesn't pause as at a sentence end. */
function testTtsTitles() {
  const { normalizeForTts: n } = require('./tts');
  assert.strictEqual(n('Mr. Obama said the other day.'), 'Mister Obama said the other day.');
  assert.strictEqual(n('Mr. and Mrs. Smith met Ms. Lee and Dr. Fauci.'),
    'Mister and Missus Smith met Miz Lee and Doctor Fauci.');
  assert.strictEqual(n('Sen. Warren and Gov. Newsom'), 'Senator Warren and Governor Newsom');
  assert.strictEqual(n('Martin Luther King Jr. said so.'), 'Martin Luther King Jr said so.');
  assert.strictEqual(n('He met King Jr. Then he left.'), 'He met King Jr. Then he left.', 'sentence-ending Jr. kept');
  assert.strictEqual(n('She lives in the U.S. now.'), 'She lives in the U.S. now.', 'initialisms untouched');
  assert.strictEqual(n('Mrs.Smith'), 'Mrs.Smith', 'needs a space before the name');
  console.log('  TTS spells out titles ✔');
}

/** Image captions, credits and alt text are never spoken. */
function testTtsSkipsCaptions() {
  const { paragraphsOf } = require('./tts');
  const say = (html) => paragraphsOf({ html });

  // A figure: picture, caption paragraph, figcaption credit.
  assert.deepStrictEqual(say('<p>Before the picture.</p>'
    + '<figure><img src="a.jpg" alt="Protesters in the square"><p>Protesters gathered at dawn.</p>'
    + '<figcaption><span>Photograph: Jane Doe</span></figcaption></figure><p>After the picture.</p>'),
  ['Before the picture.', 'After the picture.'], 'figure caption and credit skipped');

  // A figure with no picture (a pull quote) keeps its text.
  assert.deepStrictEqual(say('<figure><p>A quoted aside worth hearing.</p></figure>'),
    ['A quoted aside worth hearing.'], 'media-less figure still spoken');

  // Flattened: image then an italic caption line, then a credit line.
  assert.deepStrictEqual(say('<p><img src="a.jpg" alt=""></p><p><em>The harbour at low tide.</em></p>'
    + '<p>Jane Doe / Getty Images</p><p>The article continues here.</p>'),
  ['The article continues here.'], 'loose italic caption and agency credit skipped');

  // Flattened: a line that repeats the alt text.
  assert.deepStrictEqual(say('<img src="a.jpg" alt="A heron standing in reeds"><p>A heron standing in reeds.</p><p>Prose.</p>'),
    ['Prose.'], 'caption matching alt text skipped');

  // Guardrails: an ordinary paragraph after an image is still the article, and
  // a credit-looking line with no image before it is left alone.
  assert.deepStrictEqual(say('<img src="a.jpg" alt="x"><p>The morning began with rain.</p><p>Photo by the author, she said, was lost.</p>'),
    ['The morning began with rain.', 'Photo by the author, she said, was lost.'], 'prose after an image kept');
  assert.deepStrictEqual(say('<p><em>An italic opening line of real prose.</em></p>'),
    ['An italic opening line of real prose.'], 'italic line with no image kept');

  console.log('  TTS skips image captions ✔');
}

/** Transcript paragraphing and episode titles. */
function testTranscriptShaping() {
  const { segmentsToParagraphs, textToParagraphs, audioMeta, PARA_MAX } = require('./transcribe');
  const sentence = (i) => `This is sentence number ${i} of a long stretch of talk about building in timber.`;

  // Segment boundaries mid-sentence, with a long breath inside a sentence: the
  // sentence is stitched back together and not broken at the breath.
  const stitched = segmentsToParagraphs([
    { start: 0, end: 2, text: ' We went up to the top of' },
    { start: 5, end: 7, text: ' the tower, and it moved.' },
  ]);
  assert.deepStrictEqual(stitched, ['We went up to the top of the tower, and it moved.'], 'no break mid-sentence');

  // A monologue with no pauses: capped paragraphs, each ending a sentence.
  const mono = segmentsToParagraphs(Array.from({ length: 40 }, (_, i) =>
    ({ start: i * 4, end: i * 4 + 4, text: ' ' + sentence(i) })));
  assert.ok(mono.length > 3, 'monologue splits');
  assert.ok(mono.every((p) => p.length <= PARA_MAX && /\.$/.test(p)), 'capped, and every break is between sentences');

  // An answer after a question starts a paragraph.
  const qa = segmentsToParagraphs([
    ...Array.from({ length: 4 }, (_, i) => ({ start: i * 4, end: i * 4 + 4, text: ' ' + sentence(i) })),
    { start: 16, end: 18, text: ' So how safe is it, really?' },
    { start: 18.5, end: 22, text: ' Honestly, safer than steel.' },
  ]);
  assert.ok(/^Honestly/.test(qa[qa.length - 1]), 'answer after a question starts a paragraph');

  // Abbreviations don't end sentences (so can't host a break).
  const abbrev = segmentsToParagraphs([
    ...Array.from({ length: 11 }, (_, i) => ({ start: i, end: i + 1, text: ' ' + sentence(i) })),
    { start: 11, end: 12, text: ' We asked Dr.' },
    { start: 15, end: 16, text: ' Smith about it.' },
  ]);
  assert.ok(abbrev.some((p) => /Dr\. Smith/.test(p)), '"Dr." does not split a sentence');

  // Unpunctuated run-on text still comes out in readable pieces.
  const runOn = textToParagraphs(Array.from({ length: 300 }, (_, i) => `word${i}`).join(' '));
  assert.ok(runOn.length > 1 && runOn.every((p) => p.length <= 1000), 'run-on text is cut up');

  // Paragraph start times, which the app plays an episode in step with: a
  // paragraph starts when its first sentence does, even partway into a segment.
  const { segmentsToTimedParagraphs, paragraphsToHtml } = require('./transcribe');
  // Two equal-length sentences per 8s segment, so sentence n starts at n * 4s.
  const timed = segmentsToTimedParagraphs(Array.from({ length: 20 }, (_, k) =>
    ({ start: k * 8, end: k * 8 + 8, text: ` ${sentence(2 * k + 10)} ${sentence(2 * k + 11)}` })));
  assert.ok(timed.length > 2, 'several paragraphs');
  assert.strictEqual(timed[0].start, 0, 'first paragraph starts at 0');
  assert.ok(timed.some((p) => Number(p.text.match(/number (\d+)/)[1]) % 2 === 1), 'a break lands mid-segment');
  for (const p of timed) {
    const n = Number(p.text.match(/number (\d+)/)[1]) - 10;
    assert.ok(Math.abs(p.start - n * 4) < 0.2, `paragraph opening on sentence ${n} starts at ${p.start}, not ~${n * 4}`);
  }
  assert.strictEqual(paragraphsToHtml([{ text: 'A < B', start: 12.345 }, { text: 'untimed', start: null }]),
    '<p data-t="12.35">A &lt; B</p>\n<p>untimed</p>');
  assert.ok(segmentsToTimedParagraphs([{ text: 'No times here.' }]).every((p) => p.start == null), 'untimed text stays untimed');

  // Chosen breaks (the model's): honoured, and PARA_MAX still caps a paragraph.
  const { sentencesToParagraphsAt, adSpans, sentencesFromTranscriptHtml, PARA_MAX: CAP } = require('./transcribe');
  const sents = Array.from({ length: 40 }, (_, i) => ({ text: sentence(i), start: i * 10 }));
  const at = sentencesToParagraphsAt(sents, new Set([0, 3, 4]));
  assert.deepStrictEqual(at.slice(0, 2).map((p) => p.first), [0, 3], 'breaks fall where chosen');
  assert.strictEqual(at[1].text, sents[3].text, 'a one-sentence turn is its own paragraph');
  assert.ok(at.length > 3 && at.every((p) => p.text.length <= CAP), 'no chosen break past 4 still caps length');

  // Ads: start to the start of what follows; touching spots joined; under 30 s dropped.
  let spans = adSpans(sents, [{ first: 5, last: 7, what: 'A' }, { first: 8, last: 9, what: 'B' }], 400);
  assert.deepStrictEqual(spans.map((s) => [s.first, s.last, s.startS, s.endS]), [[5, 9, 50, 100]], 'adjacent ads are one break');
  assert.strictEqual(adSpans(sents, [{ first: 5, last: 6 }], 400).length, 0, 'a 20 s "ad" is not skipped');
  assert.strictEqual(adSpans(sents, [{ first: 5, last: 7 }], 400).length, 1, 'a 30 s ad is');
  assert.strictEqual(adSpans(sents, [{ first: 0, last: 1 }], 400).length, 1, 'a 20 s pre-roll is skipped');
  assert.strictEqual(adSpans(sents, [{ first: 1, last: 1 }], 400).length, 0, 'a 10 s spot after the top is not');
  spans = adSpans(sents, [{ first: 0, last: 2 }, { first: 37, last: 39 }], 425);
  assert.deepStrictEqual(spans.map((s) => [s.startS, s.endS]), [[0, 30], [370, 425]], 'pre-roll from 0, post-roll to the end');
  assert.strictEqual(adSpans(sents.map((s) => ({ ...s, start: null })), [{ first: 5, last: 9 }], null).length, 0,
    'untimed transcripts mark no ads');

  // Ad paragraphs carry where their break ends, and the audio length.
  assert.strictEqual(paragraphsToHtml([{ text: 'Buy socks.', start: 50, adEnd: 100 }], 400),
    '<p data-t="50.00" data-ad-end="100.00" data-dur="400.00">Buy socks.</p>');

  // An episode's preview skips its ads.
  const { transcriptExcerpt } = require('./transcribe');
  assert.strictEqual(transcriptExcerpt(
    '<p data-t="0.00" data-ad-end="30.00" data-dur="400.00">Brought to you by socks.</p>\n'
    + '<p data-t="30.00">Welcome &amp; hello.</p>\n<p data-t="40.00">Today: tea.</p>'), 'Welcome & hello. Today: tea.');
  assert.strictEqual(transcriptExcerpt('<p data-t="0.00">' + 'x'.repeat(400) + '</p>').length, 300, 'capped');
  assert.strictEqual(transcriptExcerpt('<p data-t="0.00" data-ad-end="9.00">Ad.</p>'), '', 'all ads: nothing');

  // An old transcript back into timed sentences, words untouched.
  const back = sentencesFromTranscriptHtml('<p data-t="0.00">One here. Two &amp; three.</p>\n<p data-t="20.00">Four.</p>', 30);
  assert.deepStrictEqual(back.sentences.map((s) => s.text), ['One here.', 'Two & three.', 'Four.']);
  assert.strictEqual(back.sentences[0].start, 0);
  assert.ok(back.sentences[1].start > 5 && back.sentences[1].start < 15, 'second sentence timed by its place in the paragraph');
  assert.strictEqual(back.sentences[2].start, 20);
  assert.strictEqual(sentencesFromTranscriptHtml('<p data-t="0">x.</p><p>untimed.</p>'), null, 'needs every paragraph timed');

  // Titles: embedded tags win; an episode id is no title; a real filename is.
  assert.deepStrictEqual(audioMeta('45e41c9b-f365-4349-b5f6-9ce130ede034.mp3',
    { TITLE: 'Why Wood Towers Sway', album: 'The Build Show', artist: 'Jane Host' }),
  { title: 'Why Wood Towers Sway', siteName: 'The Build Show', byline: 'Jane Host' });
  assert.strictEqual(audioMeta('45e41c9b-f365-4349-b5f6-9ce130ede034.mp3', {}).title, null, 'uuid is no title');
  assert.strictEqual(audioMeta('audio.mp3', {}).title, null, '"audio" is no title');
  assert.strictEqual(audioMeta('Ep. 42_The Thing.mp3', {}).title, 'Ep. 42 The Thing', 'real filename kept');
  assert.strictEqual(audioMeta('x.mp3', { album: 'Show', artist: 'Show' }).byline, null, 'host equal to show is not a byline');

  console.log('  Transcript paragraphs + episode titles ✔');
}

/** Which saves count as badly parsed (quality.js). */
function testProblemDetection() {
  const { detectProblem } = require('./quality');
  const url = 'https://www.nytimes.com/2026/09/17/world/americas/mexico-city-endho-dam.html';
  const long = Array.from({ length: 300 }, (_, i) => `word${i}`).join(' ');

  const failed = detectProblem({
    url, source: 'android-share', title: 'nytimes.com', excerpt: 'Fetch failed (403)',
    html: "<p>Couldn't fetch this page (HTTP 403). Original: " + url + '</p>', textContent: '',
  });
  assert.strictEqual(failed && failed.reason, 'fetch-failed', 'a 403 stub is a problem');
  assert.ok(/403/.test(failed.detail), 'and the status is in the reason');

  assert.strictEqual(detectProblem({ url, title: 'Are you a robot?', textContent: 'Please enable JavaScript and cookies to continue.' }).reason,
    'blocked', 'a bot wall is a problem');
  assert.strictEqual(detectProblem({ url, title: 'A Story', textContent: 'The first paragraph. Subscribe to continue reading.' }).reason,
    'paywall', 'a subscriber teaser is a problem');
  assert.strictEqual(detectProblem({ url, title: 'A Story', html: '<p></p>', textContent: '' }).reason,
    'empty', 'no text at all is a problem');
  assert.strictEqual(detectProblem({ url, title: 'A Story', textContent: 'Three words here.' }).reason,
    'thin', 'three words is a problem');
  const someText = Array.from({ length: 120 }, (_, i) => `word${i}`).join(' ');
  assert.strictEqual(detectProblem({ url, title: 'nytimes.com', textContent: someText }).reason,
    'unparsed', 'a domain for a title, with nothing much under it, is a problem');
  assert.strictEqual(detectProblem({ url, title: 'nytimes.com', textContent: long }), null,
    'but a domain title over a full-length article is left alone');

  // And the things that must NOT be flagged, which matter more.
  assert.strictEqual(detectProblem({ url, title: 'A Story', textContent: long }), null, 'a real article is fine');
  assert.strictEqual(detectProblem({
    url, title: 'On Paywalls', textContent: `${long} Publishers now ask you to subscribe to continue reading, which is the subject of this piece. ${long}`,
  }), null, 'a long article about paywalls is not a paywall');
  assert.strictEqual(detectProblem({ url: 'https://example.com/', title: 'Example', textContent: 'A short note.' }), null,
    'a homepage is short by nature');
  assert.strictEqual(detectProblem({ url: 'audio:abc123', source: 'audio', title: 'Episode', textContent: '' }), null,
    'an episode waiting for its transcript is not a problem');
  assert.strictEqual(detectProblem({ url, source: 'kindle', title: 'A Book', textContent: 'One highlight.' }), null,
    'a Kindle import is short on purpose');
  assert.strictEqual(detectProblem({ url, title: 'A Story', html: '', textContent: '', excerpt: '' }), null,
    'a placeholder waiting on its fetch is not yet a problem');

  console.log('  Bad-save detection ✔');
}

/** Reading a podcast feed (feeds.js). */
function testFeedParsing() {
  const { parseFeed, parseDuration } = require('./feeds');
  const xml = `<?xml version="1.0"?>
<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
  <channel>
    <title>The Build Show</title>
    <itunes:image href="https://cdn.example.com/show.jpg"/>
    <item>
      <title><![CDATA[Why Wood Towers Sway]]></title>
      <itunes:image href="https://cdn.example.com/ep42.jpg?w=1&amp;h=1"/>
      <guid isPermaLink="false">ep-42</guid>
      <pubDate>Tue, 22 Sep 2026 10:00:00 GMT</pubDate>
      <itunes:duration>1:02:03</itunes:duration>
      <enclosure url="https://cdn.example.com/ep42.mp3?token=a&amp;b=2" length="41231234" type="audio/mpeg"/>
    </item>
    <item>
      <title>An older one</title>
      <pubDate>Tue, 15 Sep 2026 10:00:00 GMT</pubDate>
      <enclosure url="https://cdn.example.com/ep41.mp3" type="audio/mpeg"/>
    </item>
    <item>
      <title>A blog post with no audio</title>
      <guid>post-1</guid>
    </item>
    <item>
      <title>A video episode</title>
      <guid>vid-1</guid>
      <enclosure url="https://cdn.example.com/ep40.mp4" type="video/mp4"/>
    </item>
  </channel>
</rss>`;
  const feed = parseFeed(xml);
  assert.strictEqual(feed.title, 'The Build Show', 'channel title, not the first item title');
  assert.strictEqual(feed.items.length, 2, 'only items with audio enclosures are episodes');
  const [first, second] = feed.items;
  assert.strictEqual(first.title, 'Why Wood Towers Sway', 'CDATA unwrapped');
  assert.strictEqual(first.guid, 'ep-42');
  assert.strictEqual(first.url, 'https://cdn.example.com/ep42.mp3?token=a&b=2', 'entities decoded in the url');
  assert.strictEqual(first.durationS, 3723, 'hh:mm:ss duration');
  assert.strictEqual(first.publishedAt, Date.parse('Tue, 22 Sep 2026 10:00:00 GMT'));
  assert.strictEqual(second.guid, second.url, 'an item with no guid is identified by its enclosure');
  assert.strictEqual(feed.imageUrl, 'https://cdn.example.com/show.jpg', 'show artwork from itunes:image');
  assert.strictEqual(first.imageUrl, 'https://cdn.example.com/ep42.jpg?w=1&h=1', 'episode art, entities decoded');
  assert.strictEqual(second.imageUrl, '', 'no episode art: the caller falls back to the show');
  assert.strictEqual(second.notes, '', 'no show notes');
  const notesOf = (inner) => parseFeed(`<rss><channel><title>T</title><item>${inner}
    <enclosure url="https://cdn.example.com/a.mp3" type="audio/mpeg"/></item></channel></rss>`).items[0].notes;
  assert.strictEqual(notesOf(`<description>&lt;p&gt;Hi &lt;b onclick="x"&gt;there&lt;/b&gt;&lt;/p&gt;&lt;script&gt;bad()&lt;/script&gt;</description>`),
    '<p>Hi <b>there</b></p>', 'escaped HTML unescaped once; attributes and scripts dropped');
  assert.strictEqual(notesOf(`<description>short</description><content:encoded><![CDATA[<p>Long <a href="javascript:x">a</a> <a href='https://e.com/?a=1&amp;b=2' target="_blank">b</a><img src="https://i/x.png"></p>]]></content:encoded>`),
    '<p>Long <a>a</a> <a href="https://e.com/?a=1&amp;b=2">b</a></p>', 'content:encoded preferred; only http(s) hrefs kept');
  assert.strictEqual(notesOf(`<itunes:summary>Line one
line two

Para &amp; two</itunes:summary>`), '<p>Line one<br>line two</p><p>Para &amp; two</p>', 'plain text keeps its breaks');
  assert.ok(notesOf(`<description>${'word '.repeat(6000)}</description>`).length <= 20003, 'long notes are cut');
  assert.strictEqual(parseFeed(`<rss><channel><title>T</title>
    <image><url>https://cdn.example.com/rss.png</url><title>T</title></image>
    <item><enclosure url="https://cdn.example.com/a.mp3" type="audio/mpeg"/></item></channel></rss>`).imageUrl,
    'https://cdn.example.com/rss.png', 'plain RSS <image><url> when there is no itunes:image');
  assert.strictEqual(parseFeed(`<rss><channel><title>T</title><itunes:image href="javascript:alert(1)"/>
    </channel></rss>`).imageUrl, '', 'only http(s) artwork');

  assert.strictEqual(parseDuration('90'), 90, 'bare seconds');
  assert.strictEqual(parseDuration('2:30'), 150, 'mm:ss');
  assert.strictEqual(parseDuration(''), null);
  assert.strictEqual(parseFeed('<rss><channel><title>Empty</title></channel></rss>').items.length, 0);
  const { feedUrlsFrom } = require('./feeds');
  assert.deepStrictEqual(feedUrlsFrom('https://a.example/rss\n  https://b.example/feed.xml, https://a.example/rss'),
    ['https://a.example/rss', 'https://b.example/feed.xml'], 'pasted URLs, deduped');
  assert.deepStrictEqual(feedUrlsFrom(`<outline xmlUrl='https://c.example/rss?x=1&amp;y=2' htmlUrl="https://c.example/"/>`),
    ['https://c.example/rss?x=1&y=2'], 'OPML: the feed, not the website');
  assert.deepStrictEqual(feedUrlsFrom('nothing here'), []);
  console.log('  Podcast feed parsing ✔');
}

/** Feed artwork onto episodes already taken, and by show name (db.js). */
function testFeedArtBackfill() {
  const { open } = require('./db');
  const store = open(fs.mkdtempSync(path.join(os.tmpdir(), 'readlater-art-')));
  const ep = (id, imageUrl) => store.insertArticle({
    id, userId: 'u1', url: `audio:${id}`, savedAt: 1, updatedAt: 1, archived: false, favorite: false,
    readParagraph: 0, source: 'podcast-feed', title: id, byline: null, siteName: 'The Build Show', excerpt: null,
    html: '<p>x</p>', textContent: 'x', imageUrl,
  });
  ep('e1', null); ep('e2', 'https://own.example/art.jpg'); ep('e3', null);
  store.insertFeed({ id: 'f1', userId: 'u1', url: 'https://example.com/rss', title: 'The Build Show', addedAt: 1 });
  store.markFeedItemSeen('f1', 'g1', 'e1');
  store.markFeedItemSeen('f1', 'g2', 'e2');
  store.markFeedItemSeen('f1', 'g3', null); // could not be taken
  const n = store.backfillFeedArt('f1', [
    { guid: 'g1', imageUrl: 'https://cdn.example.com/1.jpg' },
    { guid: 'g2', imageUrl: 'https://cdn.example.com/2.jpg' },
    { guid: 'g3', imageUrl: 'https://cdn.example.com/3.jpg' },
  ]);
  assert.strictEqual(n, 1, 'only the taken episode with no art changes');
  const e1 = store.getArticle('e1', 'u1');
  assert.strictEqual(e1.imageUrl, 'https://cdn.example.com/1.jpg');
  assert.ok(e1.updatedAt > 1, 'updatedAt moves so the app syncs the art');
  assert.strictEqual(store.getArticle('e2', 'u1').imageUrl, 'https://own.example/art.jpg', 'existing art kept');
  assert.strictEqual(store.getArticle('e3', 'u1').imageUrl, null, 'unrelated article untouched');

  assert.strictEqual(store.feedArtByTitle('u1', 'the build show'), '', 'no artwork recorded yet');
  store.touchFeed('f1', { imageUrl: 'https://cdn.example.com/show.jpg' });
  assert.strictEqual(store.feedArtByTitle('u1', 'the build show'), 'https://cdn.example.com/show.jpg', 'case-insensitive show match');
  assert.strictEqual(store.feedArtByTitle('u2', 'The Build Show'), '', "another user's feed is not used");
  store.touchFeed('f1', { checkedAt: 5 });
  assert.strictEqual(store.feedArtByTitle('u1', 'The Build Show'), 'https://cdn.example.com/show.jpg', 'a 304 check keeps the art');
  console.log('  Feed artwork backfill ✔');
}

testFeedParsing();
testFeedArtBackfill();
testProblemDetection();
testTtsSkipsCaptions();
testTtsTitles();
testTranscriptShaping();
testEmailNormalization();
testYouTube();
testRepeatedBlocks();
testPdfRunJoining();
testPdfPageFurniture();
testPdfPageLayout();
testEconomistEndMark();
testNewYorkerCartoons();
testChunkedBodyMerge();
testLiteraryReviewByline();
testEmailPreambleTrim();
const reparseDone = testReparseEngine().catch((e) => { console.error(e); process.exit(1); });
checkDockerfileCopiesEveryModule();
// testTopics points this process's Anthropic client at its own mock, so it
// waits for the reparse checks (which must see the LLM disabled) to finish.
reparseDone.then(() => testTopics()).then(() => main()).catch((e) => { console.error(e); process.exit(1); });

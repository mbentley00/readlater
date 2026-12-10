/**
 * MOBI import: pull the readable text out of an uploaded .mobi (Mobipocket /
 * older Kindle) and shape it into one article, as epub.js does for EPUBs.
 *
 * No library: like the EPUB reader's ZIP walk, the container is a few dozen
 * lines. A .mobi is a PalmDB file — a table of records — whose record 0 holds
 * the headers (PalmDOC, then MOBI, then optionally EXTH metadata) and whose
 * next records hold the book's HTML in ~4 KB slices, usually compressed with
 * PalmDOC's small LZ77 variant.
 *
 * Handled: MOBI 6 (the classic format, and the MOBI 6 half of the "combo"
 * files KindleGen wrote, which is record 0's book), and KF8-only files, read
 * by taking their main text flow (see kf8Text). Refused, with a reason:
 * DRM-protected books (Kindle store downloads) and HUFF/CDIC compression
 * (Amazon's dictionary scheme, only found on store books).
 *
 * Text only, as with EPUB: images live in their own records and articles have
 * nowhere to serve them from.
 */
'use strict';

const { documentToParagraphs, escapeText, MAX_TEXT_CHARS } = require('./epub');

const COMPRESSION_NONE = 1;
const COMPRESSION_PALMDOC = 2;
const COMPRESSION_HUFF = 17480;

/** True when [buf] is a Mobipocket book (PalmDB type/creator BOOKMOBI). */
function isMobi(buf) {
  return buf.length >= 78 && buf.toString('latin1', 60, 68) === 'BOOKMOBI';
}

/** PalmDB record table → [{start, end}] byte ranges. */
function readRecords(buf) {
  const n = buf.readUInt16BE(76);
  if (!n || 78 + n * 8 > buf.length) throw new Error('damaged record table');
  const starts = [];
  for (let i = 0; i < n; i++) starts.push(buf.readUInt32BE(78 + i * 8));
  return starts.map((start, i) => {
    const end = i + 1 < n ? starts[i + 1] : buf.length;
    if (start > end || end > buf.length) throw new Error('damaged record table');
    return { start, end };
  });
}

/**
 * PalmDOC decompression (LZ77 with a 2 KB window). Each record expands to at
 * most its declared size (4096 bytes); [limit] stops a damaged or hostile one
 * from growing without bound.
 */
function palmdocDecompress(src, limit) {
  const out = Buffer.alloc(limit);
  let o = 0;
  let i = 0;
  while (i < src.length && o < limit) {
    const c = src[i++];
    if (c === 0 || (c >= 0x09 && c <= 0x7f)) {
      out[o++] = c;
    } else if (c <= 0x08) {
      // c literal bytes follow
      for (let k = 0; k < c && i < src.length && o < limit; k++) out[o++] = src[i++];
    } else if (c >= 0xc0) {
      // a space, then the character in the low seven bits
      out[o++] = 0x20;
      if (o < limit) out[o++] = c ^ 0x80;
    } else {
      // 0x80–0xbf: back-reference, 11-bit distance and 3-bit length (+3)
      if (i >= src.length) break;
      const v = (c << 8) | src[i++];
      const dist = (v >> 3) & 0x7ff;
      const len = (v & 7) + 3;
      if (!dist || dist > o) throw new Error('corrupt compressed text');
      for (let k = 0; k < len && o < limit; k++, o++) out[o] = out[o - dist];
    }
  }
  return out.subarray(0, o);
}

/** Size of one trailing entry: a varint stored backwards at the end of [data]. */
function trailingEntrySize(data, end) {
  let n = 0;
  for (let i = Math.max(0, end - 4); i < end; i++) {
    if (data[i] & 0x80) n = 0;
    n = (n << 7) | (data[i] & 0x7f);
  }
  return n;
}

/**
 * Text records can carry trailing data after the text (indexing aids), one
 * entry per bit of the header's extra-flags. Bit 0 is multibyte-character
 * overlap, stored last and sized by its own low two bits; the others are
 * size-prefixed (backwards) entries. Returns where the text really ends.
 */
function textEnd(rec, flags) {
  let end = rec.length;
  for (let f = flags >> 1; f; f >>= 1) {
    if (f & 1) end -= trailingEntrySize(rec, end);
  }
  if (flags & 1 && end > 0) end -= (rec[end - 1] & 3) + 1;
  return Math.max(0, end);
}

/** EXTH records: type → [Buffer]. */
function readExth(rec0, at) {
  const out = new Map();
  if (at + 12 > rec0.length || rec0.toString('latin1', at, at + 4) !== 'EXTH') return out;
  const count = rec0.readUInt32BE(at + 8);
  let p = at + 12;
  for (let i = 0; i < count && p + 8 <= rec0.length; i++) {
    const type = rec0.readUInt32BE(p);
    const len = rec0.readUInt32BE(p + 4);
    if (len < 8 || p + len > rec0.length) break;
    if (!out.has(type)) out.set(type, []);
    out.get(type).push(rec0.subarray(p + 8, p + len));
    p += len;
  }
  return out;
}

/**
 * A KF8 book's text records hold every "flow" back to back: the book's HTML
 * first, then its CSS and SVG. The FDST record says where each flow ends, so
 * the HTML is flow 0. (Within it, KF8 stores each file's skeleton followed by
 * its fragments, in reading order, so parsing it as one document keeps the
 * text in order even without reassembling the files.)
 */
function kf8Text(buf, records, rec0, raw) {
  const fdstIndex = rec0.length >= 0xc4 ? rec0.readUInt32BE(0xc0) : 0xffffffff;
  const r = records[fdstIndex];
  if (!r) return raw;
  const fdst = buf.subarray(r.start, r.end);
  if (fdst.length < 20 || fdst.toString('latin1', 0, 4) !== 'FDST') return raw;
  const end = fdst.readUInt32BE(16); // flow 0: [start, end)
  return end > 0 && end <= raw.length ? raw.subarray(0, end) : raw;
}

/**
 * Returns {title, byline, html, textContent}. Throws on anything that isn't a
 * readable MOBI, with a message fit to show the uploader.
 */
async function mobiToArticle(buf, filename) {
  if (!isMobi(buf)) throw new Error('not a MOBI file');
  const records = readRecords(buf);
  const rec0 = buf.subarray(records[0].start, records[0].end);
  if (rec0.length < 16) throw new Error('damaged header');

  const compression = rec0.readUInt16BE(0);
  const textLength = rec0.readUInt32BE(4);
  const textRecords = rec0.readUInt16BE(8);
  const recordSize = rec0.readUInt16BE(10) || 4096;
  const encryption = rec0.readUInt16BE(12);
  if (encryption !== 0) {
    throw new Error('this book is DRM-protected (a Kindle store download?) and cannot be read');
  }
  if (compression === COMPRESSION_HUFF) {
    throw new Error('this book uses Kindle store (HUFF/CDIC) compression, which is not supported');
  }
  if (compression !== COMPRESSION_NONE && compression !== COMPRESSION_PALMDOC) {
    throw new Error(`unknown compression type ${compression}`);
  }

  // The MOBI header (absent in plain PalmDOC books). Offsets below are from
  // the start of record 0, as the format documents them.
  const hasMobi = rec0.length >= 0x84 && rec0.toString('latin1', 16, 20) === 'MOBI';
  const mobiLength = hasMobi ? rec0.readUInt32BE(20) : 0;
  const encoding = hasMobi ? rec0.readUInt32BE(28) : 1252;
  const version = hasMobi ? rec0.readUInt32BE(36) : 0;
  const extraFlags = hasMobi && mobiLength >= 0xe4 && rec0.length >= 0xf4 ? rec0.readUInt16BE(0xf2) : 0;
  const decoder = new TextDecoder(encoding === 65001 ? 'utf-8' : 'windows-1252');

  // The text: records 1..textRecords, trailing data stripped, decompressed.
  const limit = Math.min(MAX_TEXT_CHARS * 4, textLength || Infinity);
  const parts = [];
  let total = 0;
  for (let i = 1; i <= textRecords && i < records.length && total < limit; i++) {
    const rec = buf.subarray(records[i].start, records[i].end);
    const body = rec.subarray(0, textEnd(rec, extraFlags));
    const text = compression === COMPRESSION_PALMDOC
      ? palmdocDecompress(body, Math.max(recordSize, 4096) * 2)
      : body;
    parts.push(text);
    total += text.length;
  }
  if (total > MAX_TEXT_CHARS * 4) {
    throw new Error(`book is larger than this importer handles (over ${Math.round(MAX_TEXT_CHARS / 1e6)}M characters)`);
  }
  let raw = Buffer.concat(parts);
  if (textLength && raw.length > textLength) raw = raw.subarray(0, textLength);
  if (version >= 8) raw = kf8Text(buf, records, rec0, raw);

  const markup = decoder.decode(raw);
  // A plain PalmDOC book (no MOBI header) is text, not HTML.
  const blocks = hasMobi
    ? documentToParagraphs(markup)
    : markup.split(/\r?\n\s*\r?\n/).map((t) => ({ tag: 'p', text: t.replace(/\s+/g, ' ').trim() })).filter((b) => b.text);
  const chars = blocks.reduce((n, b) => n + b.text.length, 0);
  if (chars > MAX_TEXT_CHARS) {
    throw new Error(`book is larger than this importer handles (over ${Math.round(MAX_TEXT_CHARS / 1e6)}M characters)`);
  }

  // Metadata: EXTH 503 (title) and 100 (author), else the header's full name,
  // else the PalmDB name, else the filename.
  const exth = hasMobi && rec0.readUInt32BE(0x80) & 0x40 ? readExth(rec0, 16 + mobiLength) : new Map();
  const ex = (t) => (exth.get(t) || []).map((b) => decoder.decode(b).trim()).filter(Boolean);
  let fullName = '';
  if (hasMobi) {
    const off = rec0.readUInt32BE(0x54);
    const len = rec0.readUInt32BE(0x58);
    if (off && len && off + len <= rec0.length) fullName = decoder.decode(rec0.subarray(off, off + len)).trim();
  }
  const dbName = buf.toString('latin1', 0, 32).replace(/\0[\s\S]*$/, '').replace(/_/g, ' ').trim();
  const title = ex(503)[0] || fullName || dbName
    || String(filename).replace(/\.(mobi|prc|azw)$/i, '').replace(/[_-]+/g, ' ').trim()
    || 'MOBI book';
  const authors = [...new Set(ex(100))];

  return {
    title,
    byline: authors.length ? authors.join(', ') : null,
    html: blocks.map((p) => `<${p.tag}>${escapeText(p.text)}</${p.tag}>`).join('\n'),
    textContent: blocks.map((p) => p.text).join(' '),
  };
}

module.exports = { mobiToArticle, isMobi, palmdocDecompress };

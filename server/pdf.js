/**
 * PDF import: extract text from an uploaded PDF (Mozilla pdf.js) and shape it
 * into article paragraphs. Text-based PDFs only — scanned/image PDFs produce
 * no text and are rejected by the caller.
 */
'use strict';

const escapeText = (s) =>
  String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

/**
 * Returns {title, html, textContent, pages}. Throws on unparseable input.
 * Paragraphs are reconstructed per page by grouping text lines and splitting
 * where the vertical gap exceeds ~1.6 line heights.
 */
async function pdfToArticle(buf, filename) {
  const pdfjs = await import('pdfjs-dist/legacy/build/pdf.mjs');
  const doc = await pdfjs.getDocument({
    data: new Uint8Array(buf),
    isEvalSupported: false,
    useSystemFonts: true,
  }).promise;

  const paras = [];
  for (let p = 1; p <= doc.numPages; p++) {
    const page = await doc.getPage(p);
    const content = await page.getTextContent();

    // 1. merge runs into lines (same rounded baseline y)
    const lines = runsToLines(content.items);

    // The page's body column: the commonest left edge, and the right edge most
    // lines reach. Books set paragraphs with a first-line indent and no extra
    // space, so gaps alone would run a whole page into one paragraph.
    const lefts = new Map();
    for (const l of lines) lefts.set(Math.round(l.x), (lefts.get(Math.round(l.x)) || 0) + 1);
    const margin = lines.length ? +[...lefts].sort((a, b) => b[1] - a[1])[0][0] : 0;
    const ends = lines.map((l) => l.end).sort((a, b) => a - b);
    const right = ends.length ? ends[Math.floor(ends.length * 0.8)] : 0;
    const bodyLines = (lefts.get(margin) || 0) >= 4;   // enough lines to trust margin/right

    // 2. split lines into paragraphs: on large vertical gaps, on a first-line
    // indent, and after a short line that closes a sentence.
    let para = '';
    let prev = null;
    let prevH = 12;
    for (const l of lines) {
      const h = Math.max(l.height || prevH, 6);
      let brk = false;
      if (prev) {
        if (prev.y - l.y > Math.max(prevH, 8) * 1.6) brk = true;
        else if (bodyLines) {
          const indented = l.x > margin + h * 0.7;
          const prevIndented = prev.x > margin + h * 0.7;
          if (indented && !(prevIndented && Math.abs(prev.x - l.x) < 2)) brk = true;
          else if (!indented && prevIndented && Math.abs(prev.x - l.x) > h * 0.7
            && prev.end < right - h * 2) brk = true;           // a block quote's end
          else if (prev.end < right - h * 3 && /[.!?:"”’)]$/.test(prev.text)) brk = true;
        }
      }
      if (brk) {
        if (para.trim()) paras.push(para.trim());
        para = '';
      }
      // de-hyphenate words broken across lines
      para = para.endsWith('-') ? para.slice(0, -1) + l.text : `${para} ${l.text}`.trim();
      prev = l;
      prevH = l.height || prevH;
    }
    if (para.trim()) paras.push(para.trim());
  }

  const meta = await doc.getMetadata().catch(() => null);
  const metaTitle = meta && meta.info && typeof meta.info.Title === 'string' ? meta.info.Title.trim() : '';
  const title = metaTitle || String(filename).replace(/\.pdf$/i, '').replace(/[_-]+/g, ' ').trim() || 'PDF document';

  const clean = cleanPdfParagraphs(paras).paras;
  return {
    title,
    html: clean.map((p) => `<p>${escapeText(p)}</p>`).join('\n'),
    textContent: clean.join(' '),
    pages: doc.numPages,
  };
}

/**
 * pdf.js text items -> lines of {y, x, end, text, height}. Runs on one baseline
 * are joined with a space only where the page has one. Some publishers' PDFs
 * (MIT Press's open-access books among them) cut words into runs at every
 * hyphenation point, and start each continuation with a space glyph set flush
 * against the previous run: "Mas", " sa", " chu", " setts". Reading those
 * spaces as word breaks gave "in ter est ing ques tions". A real space is a
 * run of its own, sits inside a run, or leaves a visible gap; a leading space
 * on a run that carries straight on, in the same font, is one of these.
 */
const SOFT_HYPHEN = new RegExp(String.fromCharCode(0xad), 'g');

function runsToLines(items) {
  const lines = [];
  let line = null;
  let spaceAfter = false;   // the previous run ended in (or was only) whitespace
  for (const item of items) {
    const raw = (item.str || '').replace(SOFT_HYPHEN, '');
    const str = raw.trim();
    const x = item.transform[4];
    const end = x + (item.width || 0);
    if (!str) {
      if (raw && line && Math.abs(Math.round(item.transform[5]) - line.y) <= 2) {
        spaceAfter = true;
        line.last = Math.max(line.last, end);
      }
      continue;
    }
    const y = Math.round(item.transform[5]);
    // Footnote/endnote reference marks ("…uranium.”¹¹⁶ Of those…"): a run of
    // digits or note symbols set smaller than the line and raised off its
    // baseline. Left in, the raised baseline made each one a line of its
    // own, so the reader showed "116" as a paragraph and broke the sentence
    // around it. Readers here don't want the markers at all, so drop them.
    if (line && isNoteMark(item, str, line)) continue;
    if (line && Math.abs(y - line.y) <= 2) {
      const size = Math.abs(item.transform[0]) || item.height || line.height || 12;
      const gap = x - line.last;
      const flush = Math.abs(gap) < size * 0.05 && item.fontName === line.font;
      const space = spaceAfter || (!flush && (/^\s/.test(raw) || gap > size * 0.15 || gap < -size));
      line.text += (space ? ' ' : '') + str;
      line.x = Math.min(line.x, x);
      line.end = Math.max(line.end, end);
      line.last = end;
    } else {
      line = { y, x, end, last: end, text: str, height: item.height || 12, size: runSize(item) };
      lines.push(line);
    }
    line.font = item.fontName;
    spaceAfter = /\s$/.test(raw);
  }
  return lines;
}

const runSize = (item) => Math.abs(item.transform[0]) || item.height || 12;

/** A superscript note reference on [line]: digits/note symbols only, at most
 *  ~80% of the line's type size, with its baseline raised above the line's
 *  but by less than the line's own size (so not the next line up). */
function isNoteMark(item, str, line) {
  if (!/^[\d*†‡§¶,\-–]{1,6}$/.test(str)) return false;
  const size = runSize(item);
  if (!line.size || size > line.size * 0.8) return false;
  const rise = item.transform[5] - line.y;
  return rise > 1 && rise < line.size;
}

// Per-page stamps that publisher download portals print on every page. MIT
// Press open-access chapters carry two ("This is a portion of the eBook at
// doi:…" and "Downloaded from direct.mit.edu/… by guest on 23 November 2026");
// the "Downloaded from … by guest on <date>" form is the Silverchair platform's
// and shows up on other university presses' PDFs too.
const STAMPS = [
  /\s*This is a (?:portion|section) of (?:the eBook at )?doi:\s?10\.\d+\/\S+/gi,
  /\s*Downloaded from \S+ by guest on \d{1,2} [A-Z][a-z]+ \d{4}/g,
];

// Joining across a page break: never after closing punctuation; otherwise when
// the next part starts lowercase, or this one ends on a lowercase letter,
// comma, semicolon or hyphen (a heading rarely sits at the foot of a page).
const CLOSED = /[.!?:"”’)\]]$/;
const OPEN_END = /[a-z,;\-–—]$/;
const shape = (s) => s.replace(/\d+/g, '#').replace(/\s+/g, ' ').trim();

/**
 * Take page furniture out of reconstructed PDF paragraphs: the publisher stamps
 * above, and running heads/feet ("10 Chapter 1", "Do You Need a Computer at
 * Home? 11") — short paragraphs that open or close with a page number, whose
 * shape recurs at least three times with that number rising each time. Where
 * the furniture interrupted a sentence at a page break, the two halves are
 * joined back together.
 *
 * Returns {paras, map}: map[i] is the new index of old paragraph i (a removed
 * one maps to the paragraph that preceded it), so stored reading positions and
 * highlight paragraph indexes can follow.
 */
function cleanPdfParagraphs(input) {
  // running heads: shape → page numbers in document order
  const seen = new Map();
  for (const p of input) {
    const m = p.length <= 120 && (/^(\d{1,4}) \S/.exec(p) || /\S (\d{1,4})$/.exec(p));
    if (!m) continue;
    const k = shape(p);
    if (!seen.has(k)) seen.set(k, []);
    seen.get(k).push(+m[1]);
  }
  const heads = new Set();
  for (const [k, nums] of seen) {
    if (nums.length >= 3 && nums.every((n, i) => i === 0 || n > nums[i - 1])) heads.add(k);
  }
  // A head's words with the page number stripped, to catch one that got glued
  // onto the end of a paragraph (the first page's foot often does).
  const headTails = [...heads]
    .map((k) => k.replace(/^# | #$/g, ''))
    .filter((t) => t.length >= 8 && !t.includes('#'))
    .map((t) => new RegExp(`\\s+\\d{1,4} ${t.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`));

  const out = [];
  const map = [];
  let broken = false;      // furniture sat between out[out.length-1] and what follows
  for (const raw of input) {
    let p = raw;
    let stamped = false;
    for (const re of STAMPS) p = p.replace(re, () => { stamped = true; return ''; });
    p = p.trim();
    if (stamped) for (const re of headTails) p = p.replace(re, '').trim();
    if (!p || heads.has(shape(p))) {
      map.push(Math.max(out.length - 1, 0));
      broken = true;
      continue;
    }
    const prev = out[out.length - 1];
    if (broken && prev && !CLOSED.test(prev) && (/^[a-z]/.test(p) || OPEN_END.test(prev))) {
      out[out.length - 1] = prev.endsWith('-') ? prev.slice(0, -1) + p : `${prev} ${p}`;
    } else {
      out.push(p);
    }
    map.push(out.length - 1);
    broken = stamped;
  }

  // The colophon MIT Press Direct appends to each chapter PDF: book title,
  // "By: author", "Citation: … DOI: ISBN …", then publisher address, ©,
  // licence, ISBN and the EU representative line. Anchored on the Citation
  // line; runs to the last colophon-looking paragraph within reach.
  const ci = out.findIndex((p) => /^Citation:.*\bDOI:/.test(p));
  if (ci >= 0) {
    let start = ci;
    if (/^By:/.test(out[ci - 1] || '')) {
      start = ci - 1;
      if (start > 0 && out[start - 1].length < 200) start--;
    }
    let end = ci;
    const COLOPHON = /EU Authori[sz]ed Representative|MIT Press Direct\s*$|\bISBN\b|Library of Congress|Cataloging|©/i;
    for (let j = ci + 1; j < Math.min(out.length, ci + 25); j++) if (COLOPHON.test(out[j])) end = j;
    const n = end - start + 1;
    out.splice(start, n);
    for (let i = 0; i < map.length; i++) {
      if (map[i] > end) map[i] -= n;
      else if (map[i] >= start) map[i] = Math.max(start - 1, 0);
    }
  }

  // A book's endnotes (and the bibliography and index after them): from a
  // "Notes" heading to the end. Only when everything from there on reads as
  // reference matter — short paragraphs, nearly all with numbers in them
  // (in From Pinballs to Pixels: median 44 chars, 89% with digits, against
  // 651 chars for the prose) — so notes printed after each chapter, with more
  // chapters following, are never cut. Not in the first 15%: that is the
  // table of contents' "Chapter Notes . . . 383".
  const NOTES_HEAD = /^(?:Chapter Notes|Notes|Endnotes|Notes and Sources)(?:\s|$)/;
  for (let i = Math.ceil(out.length * 0.15); i < out.length; i++) {
    if (!NOTES_HEAD.test(out[i])) continue;
    const tail = out.slice(i);
    if (tail.length < 5) break;
    const lens = tail.map((p) => p.length).sort((a, b) => a - b);
    const digits = tail.filter((p) => /\d/.test(p)).length / tail.length;
    if (lens[lens.length >> 1] >= 150 || digits < 0.75) continue;
    out.splice(i);
    for (let k = 0; k < map.length; k++) if (map[k] >= i) map[k] = Math.max(i - 1, 0);
    break;
  }
  return { paras: out, map };
}

/**
 * Follow positions from one paragraphing of a text to another (a PDF
 * re-imported after the paragraph splitter improved). Text is compared with
 * everything but letters and digits stripped, so hyphenation, spacing and
 * punctuation differences between the two parses don't matter.
 *
 * Returns { para(i), text(s, hint) }: para maps old paragraph i to the new
 * paragraph holding its opening words; text finds the new paragraph holding
 * the string s (a highlight), falling back to para(hint). Both fall back to
 * the same relative place in the text when no match is found.
 */
function reanchor(oldParas, newParas) {
  const norm = (s) => String(s).toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '');
  const starts = [];
  let all = '';
  for (const p of newParas) { starts.push(all.length); all += norm(p); }
  const oldStarts = [];
  let oldLen = 0;
  for (const p of oldParas) { oldStarts.push(oldLen); oldLen += norm(p).length; }
  const at = (off) => {
    let lo = 0, hi = starts.length - 1;
    while (lo < hi) { const mid = (lo + hi + 1) >> 1; if (starts[mid] <= off) lo = mid; else hi = mid - 1; }
    return Math.max(lo, 0);
  };
  const near = (probe, guess) => {
    if (probe.length < 12) return -1;
    // the occurrence closest to where the text should be
    let best = -1;
    for (let k = all.indexOf(probe); k >= 0; k = all.indexOf(probe, k + 1)) {
      if (best < 0 || Math.abs(k - guess) < Math.abs(best - guess)) best = k;
    }
    return best;
  };
  const guessOf = (i) => (oldLen ? Math.round(oldStarts[i] / oldLen * all.length) : 0);
  const para = (i) => {
    if (!Number.isInteger(i) || i < 0 || !newParas.length) return i;
    if (i >= oldParas.length) return newParas.length - 1;
    const k = near(norm(oldParas[i]).slice(0, 60), guessOf(i));
    return at(k >= 0 ? k : guessOf(i));
  };
  const text = (s, hint) => {
    const k = near(norm(s).slice(0, 80), Number.isInteger(hint) && hint >= 0 && hint < oldParas.length ? guessOf(hint) : 0);
    return k >= 0 ? at(k) : para(hint);
  };
  return { para, text };
}

module.exports = { pdfToArticle, cleanPdfParagraphs, reanchor, runsToLines };

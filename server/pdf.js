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

  const pages = [];
  for (let p = 1; p <= doc.numPages; p++) {
    const page = await doc.getPage(p);
    const content = await page.getTextContent();
    const [, bottom, , top] = page.view;
    pages.push({ lines: runsToLines(uprightRuns(content.items)), bottom, top });
  }
  const paras = pagesToParagraphs(pages);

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
 * Pages of text lines ({lines, bottom, top}) -> paragraphs, with the page
 * furniture taken out while it is still known where on the page it stood.
 */
function pagesToParagraphs(pages) {
  const paras = [];
  let full = false;      // the last page's last line ran the full width
  for (const lines of dropFootnotes(dropFurniture(pages))) {
    const before = paras.length;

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
    let quoted = false;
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
          else if (!indented && prevIndented && quoted && Math.abs(prev.x - l.x) > h * 0.7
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
      // two lines running at one indent: a block quote, not a first line
      quoted = !!prev && Math.abs(prev.x - l.x) < 2 && l.x > margin + h * 0.7;
      prev = l;
      prevH = l.height || prevH;
    }
    if (para.trim()) paras.push(para.trim());

    // a sentence the page break cut in two
    if (before > 0 && paras.length > before && continues(paras[before - 1], paras[before])
      && (full || /^[a-z]/.test(paras[before]))) {
      paras.splice(before - 1, 2, joinParts(paras[before - 1], paras[before]));
    }
    if (prev) full = prev.end >= right - prevH * 6;   // ragged right: short by up to a long word
  }
  return paras;
}

/**
 * The page's upright text. Runs set at an angle on a page of ordinary text are
 * stamps: arXiv's id up the left margin, Wiley's "Downloaded from…" down the
 * right one, a diagonal DRAFT. A page that is mostly sideways (a turned table)
 * is left as it is.
 */
function uprightRuns(items) {
  const angled = (it) => Math.abs(it.transform[1]) > Math.abs(it.transform[0]) * 0.05;
  let up = 0, off = 0;
  for (const it of items) {
    const n = (it.str || '').trim().length;
    if (angled(it)) off += n; else up += n;
  }
  return off && off < up ? items.filter((it) => !angled(it)) : items;
}

// How far in from the top and bottom edge furniture is looked for, as a share
// of the page's height.
const EDGE = 0.15;
const BARE_NUMBER = /^\W*(?:\d+|[ivxlc]+)\W*$/;
const romanValue = (s) => {
  const v = { i: 1, v: 5, x: 10, l: 50, c: 100 };
  return [...s].reduce((sum, ch, i) => sum + (v[ch] < (v[s[i + 1]] || 0) ? -v[ch] : v[ch]), 0);
};

/** The page numbers a head or foot could be carrying: a number at either end
 *  of it ("174 Chapter 5", "Introduction 3", "[62]", "– 4 –", "Page 2 of 9",
 *  "xii"). "4. Next question" is a numbered item, not a page number. */
function pageNumbers(text) {
  const t = text.replace(/^[\s[(|–—-]+|[\s\])|–—-]+$/g, '');
  const nums = [];
  let m = /^([ivxlc]{1,7})(?: \p{Lu}|$)/u.exec(t) || /[\s|[(]([ivxlc]{1,7})$/.exec(t);
  if (m) nums.push(romanValue(m[1]));
  m = /^(?:page |p\. ?)?(\d{1,4})(?![\d.,:)]|\/\d+\/)/i.exec(t);
  if (m) nums.push(+m[1]);
  m = /(?:^|[\s|[(])(\d{1,4})$/.exec(t);
  if (m) nums.push(+m[1]);
  m = /(\d{1,4}) ?(?:\/|of) ?\d{1,4}$/i.exec(t);
  if (m) nums.push(+m[1]);
  return [...new Set(nums)];
}

/**
 * Running heads and feet, page numbers and download stamps, found by what they
 * do from page to page rather than by what they say. Among the lines near the
 * top and bottom edge, furniture is
 *  - a line whose page number keeps step with the pages (174 on the 4th page,
 *    175 on the 5th…), whatever text is beside it;
 *  - a line that says the same thing, digits aside, at the same height on
 *    several pages, where the pages have little else at that height (a label
 *    like "Prompt:" that often opens a page is at the height of the text);
 *  - a short line set apart from the text at a height where the above keep
 *    turning up: a head that changes with every section;
 *  - a known publisher stamp (STAMP_LINES), even if it is there only once.
 * Returns the remaining lines of each page.
 */
function dropFurniture(input) {
  const pages = input.filter((pg, i) => !(i === 0 && input.length > 1 && isCoverSheet(pg.lines)));
  const drop = new Set();
  const edge = [];   // {l, p, top, y (from its own edge), nums}
  pages.forEach((pg, p) => {
    const h = pg.top - pg.bottom;
    for (const l of pg.lines) {
      const up = (l.y - pg.bottom) / h;
      const isTop = up > 1 - EDGE;
      if (!isTop && up >= EDGE) continue;
      edge.push({ l, p, top: isTop, y: isTop ? pg.top - l.y : l.y - pg.bottom, h,
        nums: l.text.length <= 120 ? pageNumbers(l.text) : [] });
    }
  });
  const few = pages.length < 4;
  const need = few ? Math.max(2, pages.length) : 3;
  const level = (a, b) => Math.abs(a.y - b.y) <= Math.max(3, a.h * 0.006);
  const group = (keysOf) => {
    const m = new Map();
    for (const e of edge) for (const k of keysOf(e)) {
      if (!m.has(k)) m.set(k, []);
      m.get(k).push(e);
    }
    return m.values();
  };
  const pagesIn = (es) => new Set(es.map((e) => e.p)).size;
  // Is e's height one where most pages that have a line there have furniture?
  const standsApart = (e, found) => {
    const near = (o) => o.top === e.top && level(o, e);
    return pagesIn(found.filter(near)) >= Math.max(need, pagesIn(edge.filter(near)) * 0.5);
  };

  // page numbers in step with the pages. Three in a row by chance (years,
  // scores) don't share a height, so at least that many must.
  const trimmed = new Map();
  for (const es of group((e) => (few && e.l.text.length > 60 ? [] : e.nums.map((n) => `${n - e.p}`)))) {
    const levels = es.filter((e) => pagesIn(es.filter((o) => o.top === e.top && level(o, e))) >= need);
    if (!levels.length) continue;
    const bare = levels.filter((e) => BARE_NUMBER.test(e.l.text)).length;
    for (const e of levels) {
      // a long caption that ran down onto the page number's line: only the
      // number goes
      const rest = e.l.text.replace(/\s+\d{1,4}$/, '');
      if (bare > levels.length / 2 && rest.length > 50 && rest !== e.l.text) trimmed.set(e.l, { ...e.l, text: rest });
      else drop.add(e.l);
    }
    // the same numbering elsewhere: a chapter's first page has it at the foot
    for (const e of es) if (BARE_NUMBER.test(e.l.text)) drop.add(e.l);
  }
  // the same words at the same height
  const same = [];
  // ("3. A question" and "4. A question" are two items, not one head)
  const words = (s) => (/^\d+[.)]/.test(s) ? s : shape(s).toLowerCase());
  for (const es of group((e) => [`${e.top}|${words(e.l.text)}`])) {
    // a bare number says nothing by recurring; those are the case above
    if (!/\p{L}/u.test(es[0].l.text)) continue;
    for (const e of es) if (pagesIn(es.filter((o) => level(o, e))) >= need) same.push(e);
  }
  const recurring = [...same, ...edge.filter((e) => drop.has(e.l))];
  for (const e of same) if (standsApart(e, recurring)) drop.add(e.l);
  for (const pg of pages) for (const l of pg.lines) if (STAMP_LINES.some((re) => re.test(l.text))) drop.add(l);

  // Heights where furniture lives: whatever else is on them, set apart from
  // the text and no bigger than it, belongs to the head or foot too.
  const found = edge.filter((e) => drop.has(e.l));
  const bodySize = commonSize(pages);
  for (const e of edge) {
    if (drop.has(e.l) || trimmed.has(e.l) || e.l.text.length > 90 || /[.,;:]$/.test(e.l.text) || e.l.size > bodySize * 1.15) continue;
    if (!standsApart(e, found)) continue;
    const inward = pages[e.p].lines
      .filter((l) => l !== e.l && !drop.has(l) && Math.abs(l.y - e.l.y) > 3)
      .map((l) => (e.top ? e.l.y - l.y : l.y - e.l.y));
    if (inward.some((d) => d < 0)) continue;              // text further out
    if (Math.min(Infinity, ...inward) > bodySize * 1.6) drop.add(e.l);
  }

  return pages.map((pg) => titleFirst(
    pg.lines.filter((l) => !drop.has(l)).map((l) => trimmed.get(l) || l)));
}

/** The type size most of the document's text is set in. */
function commonSize(pages) {
  const sizes = new Map();
  for (const pg of pages) for (const l of pg.lines) {
    const s = Math.round((l.textSize || l.size) * 2) / 2;
    sizes.set(s, (sizes.get(s) || 0) + l.text.length);
  }
  return sizes.size ? [...sizes].sort((a, b) => b[1] - a[1])[0][0] : 12;
}

/** Some books draw a chapter's title after the text of its first page, which
 *  put it at the foot of that page, mid-sentence. Lines drawn last that stand
 *  above everything drawn before them go first. */
function titleFirst(lines) {
  const lowest = [];    // of the lines from i on
  for (let i = lines.length - 1, y = Infinity; i >= 0; i--) lowest[i] = y = Math.min(y, lines[i].y);
  let highest = -Infinity;
  for (let i = 1; i < lines.length; i++) {
    highest = Math.max(highest, lines[i - 1].y);
    if (lowest[i] > highest + 2) return [...lines.slice(i), ...lines.slice(0, i)];
  }
  return lines;
}

/** A sheet the download site put in front of the document. */
function isCoverSheet(lines) {
  const t = lines.map((l) => l.text).join(' ');
  return /\bJSTOR\b/.test(t) && /Stable URL:|Terms (?:&|and) Conditions of Use/i.test(t) && /not-for-profit service|Your use of the JSTOR/i.test(t)
    || /See discussions, stats, and author profiles for this publication at/i.test(t)
    || /To cite this article:/i.test(t) && /To link to this article:/i.test(t);
}

/**
 * Footnotes, which are left out as a book's endnotes are (cleanPdfParagraphs):
 * read straight through they land in the middle of whatever sentence runs over
 * the page. A footnote is small type below the last line of the text, starting
 * with a raised number or note symbol; small type without one (a caption, a
 * quotation) stays, unless it finishes a note the page before left open.
 */
function dropFootnotes(pages) {
  const body = commonSize(pages.map((lines) => ({ lines })));
  const small = (l) => (l.textSize || l.size) <= body * 0.93;
  let open = false;
  return pages.map((lines) => {
    const text = lines.filter((l) => !small(l));
    if (!text.length) { open = false; return lines; }
    const floor = Math.min(...text.map((l) => l.y));
    const foot = lines.filter((l) => small(l) && l.y < floor).sort((a, b) => b.y - a.y);
    const isMark = (l, i) => {
      if (!/^(?:\d{1,3}|[*†‡§¶]{1,3})(?:\s|$)/.test(l.text)) return false;
      if (l.textSize > l.size * 1.2) return true;                  // mark and note on one line
      const next = foot[i + 1];                                    // mark raised onto its own
      return /^\S+$/.test(l.text) && !!next && next.size > l.size * 1.2
        && l.y - next.y < next.size && next.x >= l.x;
    };
    let from = foot.findIndex(isMark);
    if (open && foot.length && !/^(?:fig|table|source|photo|plate|map)/i.test(foot[0].text)) from = 0;
    if (from < 0) { open = false; return lines; }
    const cut = new Set(foot.slice(from));
    open = !CLOSED.test(foot[foot.length - 1].text);
    return lines.filter((l) => !cut.has(l));
  });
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
      line.textSize = Math.max(line.textSize, runSize(item));
    } else {
      line = { y, x, end, last: end, text: str, height: item.height || 12, size: runSize(item), textSize: runSize(item) };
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

// Whole lines that are only ever stamps, wherever they stand and however few
// pages the document has. Each is anchored to the site's own wording, so that
// a sentence which happens to mention downloading something isn't one.
const STAMP_LINES = [
  /^This content downloaded from\b/i,                                     // JSTOR
  /^All use subject to (?:https?:|JSTOR)/i,
  /^Authorized licensed use limited to:/i,                                // IEEE
  /^(?:This (?:article|document|PDF|content|file) was )?(?:down)?loaded (?:from|by) .*(?:https?:|www\.|\bby guest\b|\bon \d{1,2} \w+,? \d{4}|\bon \w+ \d{1,2},? \d{4}|\d{1,2}\/\d{1,2}\/\d{2,4})/i,
  // not a bare "Retrieved from https://…", which is how references end
  /^This (?:article|document|page|PDF|content|file|copy|work) (?:was|is|has been) (?:accessed|retrieved|printed|obtained) (?:from|at|via|on|by)\b/i,
  /^https?:\/\/doi\.org\/\S+ Published online by Cambridge/i,
  /^Published online by Cambridge University Press$/i,
  /^Electronic copy available at: ?https?:/i,                             // SSRN
  /^View publication stats$/i,                                            // ResearchGate
  /^Brought to you by \|/i, /^(?:Un)?authenticated(?: \||$)/i, /^Download Date \|/i, // De Gruyter
  /^https?:\/\/\S+ (?:Page )?\d{1,3} ?(?:\/|of) ?\d{1,3}$/i,                // a browser's print footer
];

// Joining across a page break: never after closing punctuation; otherwise when
// the next part starts lowercase, or this one ends on a lowercase letter,
// comma, semicolon or hyphen (a heading rarely sits at the foot of a page).
const CLOSED = /[.!?:"”’)\]]$/;
const OPEN_END = /[a-z,;\-–—]$/;
const continues = (prev, next) => !CLOSED.test(prev) && (/^[a-z]/.test(next) || OPEN_END.test(prev));
const joinParts = (prev, next) => (prev.endsWith('-') ? prev.slice(0, -1) + next : `${prev} ${next}`);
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
    if (broken && prev && continues(prev, p)) {
      out[out.length - 1] = joinParts(prev, p);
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

module.exports = { pdfToArticle, pagesToParagraphs, uprightRuns, cleanPdfParagraphs, reanchor, runsToLines };

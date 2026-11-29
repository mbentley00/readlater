/**
 * Photo highlights: a phone photo of a printed page becomes text the user can
 * trim to the passage they want to keep, and a photo of a cover names the
 * book it goes under. Both are read by Claude Haiku 5.5 (vision), the same
 * cheap model topic search uses.
 *
 * Enabled when ANTHROPIC_API_KEY is set (ANTHROPIC_BASE_URL is honoured, which
 * the test suite uses to point at a mock).
 */
'use strict';

const MODEL = 'claude-haiku-5-5';
const MAX_IMAGE_BYTES = 5 * 1024 * 1024; // the API's per-image limit (base64-decoded)

let client = null;
function getClient() {
  if (!process.env.ANTHROPIC_API_KEY) return null;
  if (!client) {
    const Anthropic = require('@anthropic-ai/sdk');
    client = new Anthropic();
  }
  return client;
}

const enabled = () => !!process.env.ANTHROPIC_API_KEY;

/** The image's media type from its first bytes; null when it isn't one the API takes. */
function mediaTypeOf(buf) {
  if (buf.length > 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return 'image/jpeg';
  if (buf.length > 8 && buf.subarray(0, 8).equals(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]))) return 'image/png';
  if (buf.length > 12 && buf.subarray(0, 4).toString('latin1') === 'RIFF' && buf.subarray(8, 12).toString('latin1') === 'WEBP') return 'image/webp';
  return null;
}

const PAGE_PROMPT = `This image shows text someone wants to keep a passage from. It may be a photo of a printed page (or two facing pages, possibly at an angle or curved), a screenshot of an e-reader, a web article, a document or a social post, or a photo of a screen.
Transcribe the reading text exactly, word for word, in reading order.
- One entry in "paragraphs" per paragraph of the text, as {"text", "complete"}. Join lines within a paragraph, and rejoin words hyphenated across a line break. Follow columns in order.
- "complete" is false when the paragraph is cut off by the edge of the image — it starts above the top edge (the first visible line continues a sentence from before) or runs on past the bottom edge (the last visible line stops mid-sentence or mid-paragraph) — and true when the whole paragraph is in view. Still transcribe the visible part of a cut-off paragraph.
- Leave out everything that isn't the text itself: running heads, page numbers, phone status bars, app toolbars and buttons, reading-progress lines, menus, ads, like/share counts, and text from neighbouring pages that is only partly in frame.
- Headings go in as their own short paragraphs. Footnotes and captions go in as their own paragraphs, after the body text.
- "page": where this is in its source, as shown: a printed page number ("123", "123–124"), an e-reader location or page ("Location 1234", "Page 12 of 300"); empty string if none is shown.
- "marked": the exact text of any passage the reader has marked (underlined, highlighted, bracketed or margin-lined by hand, or highlighted in an app), copied the same way; empty string if nothing is marked.
Do not correct, summarise, or add anything.`;

const PAGE_SCHEMA = {
  type: 'object',
  properties: {
    paragraphs: {
      type: 'array',
      items: {
        type: 'object',
        properties: { text: { type: 'string' }, complete: { type: 'boolean' } },
        required: ['text', 'complete'],
        additionalProperties: false,
      },
    },
    page: { type: 'string' },
    marked: { type: 'string' },
  },
  required: ['paragraphs', 'page', 'marked'],
  additionalProperties: false,
};

const COVER_PROMPT = `This is a photo or image of a book: its cover, spine, title page, or a store or library listing for it.
Give the book's title (with subtitle after a colon, if there is one) and its author(s) as printed, in normal capitalisation.
Use empty strings for anything you cannot read.`;

const COVER_SCHEMA = {
  type: 'object',
  properties: {
    title: { type: 'string' },
    author: { type: 'string' },
  },
  required: ['title', 'author'],
  additionalProperties: false,
};

async function ask(buf, prompt, schema) {
  const c = getClient();
  if (!c) throw Object.assign(new Error('photo reading is not configured (no ANTHROPIC_API_KEY)'), { status: 503 });
  const mediaType = mediaTypeOf(buf);
  if (!mediaType) throw Object.assign(new Error('not a JPEG, PNG or WebP image'), { status: 400 });
  if (buf.length > MAX_IMAGE_BYTES) throw Object.assign(new Error('image is larger than 5 MB'), { status: 413 });
  const response = await c.messages.create({
    model: MODEL,
    max_tokens: 8000,
    // Transcription needs no reasoning: thinking off (allowed on Haiku 5.5 at
    // effort high or below) is what makes a photo come back in seconds.
    thinking: { type: 'disabled' },
    output_config: { effort: 'low', format: { type: 'json_schema', schema } },
    messages: [{
      role: 'user',
      content: [
        { type: 'image', source: { type: 'base64', media_type: mediaType, data: buf.toString('base64') } },
        { type: 'text', text: prompt },
      ],
    }],
  });
  if (response.stop_reason === 'refusal') throw Object.assign(new Error('the photo could not be read'), { status: 422 });
  if (response.stop_reason === 'max_tokens') throw Object.assign(new Error('too much text in one photo'), { status: 422 });
  const text = response.content.filter((b) => b.type === 'text').map((b) => b.text).join('');
  try {
    return JSON.parse(text);
  } catch {
    throw Object.assign(new Error('the photo could not be read'), { status: 502 });
  }
}

const clean = (s, max) => String(s || '').replace(/\s+/g, ' ').trim().slice(0, max);

/** {paragraphs: string[], complete: boolean[], page, marked} for a photo of a
 *  page; complete[i] is false for a paragraph cut off by the image's edge. */
async function readPage(buf) {
  const r = await ask(buf, PAGE_PROMPT, PAGE_SCHEMA);
  return {
    ...(() => {
      const ps = (Array.isArray(r.paragraphs) ? r.paragraphs : [])
        .map((p) => (typeof p === 'string' ? { text: p, complete: true } : p || {}))
        .map((p) => ({ text: clean(p.text, 20000), complete: p.complete !== false }))
        .filter((p) => p.text);
      return { paragraphs: ps.map((p) => p.text), complete: ps.map((p) => p.complete) };
    })(),
    page: clean(r.page, 40),
    marked: clean(r.marked, 20000),
  };
}

/** {title, author} for a photo of a cover. */
async function readCover(buf) {
  const r = await ask(buf, COVER_PROMPT, COVER_SCHEMA);
  return { title: clean(r.title, 300), author: clean(r.author, 200) };
}

module.exports = { enabled, readPage, readCover, mediaTypeOf };

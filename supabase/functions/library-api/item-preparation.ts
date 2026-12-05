import rules from "./rules.json" with { type: "json" };
import { isMetadataUrlEligible } from "./metadata-url.ts";

export interface ItemPreparationInput {
  url: string;
  shared_text?: string;
  title?: string;
  note?: string;
  category_ids?: string[];
}

export interface ItemUpdateInput {
  expected_version: number;
  title?: string | null;
  note?: string | null;
  category_ids?: string[];
}

export interface ItemCategoryReference {
  id: string;
  name: string;
}

export interface ItemExtractionMeta {
  adapter_version?: string;
  final_url?: string | null;
  title_truncated?: boolean;
  description_truncated?: boolean;
  body_truncated?: boolean;
  last_checked_at?: string;
  error_code?: string | null;
}

export interface ItemUpdateSnapshot {
  version: number;
  url: string;
  user_title: string | null;
  fetched_title: string | null;
  shared_text: string | null;
  description: string | null;
  body_text: string | null;
  note: string | null;
  category_refs: ItemCategoryReference[];
  metadata_state: string;
  ocr_state: string;
  extraction_meta: ItemExtractionMeta;
  active_asset: null | {
    ocr_text?: string | null;
    ocr_truncated?: boolean;
  };
}

export type SearchField =
  | "user_title"
  | "fetched_title"
  | "note"
  | "ocr"
  | "shared"
  | "description"
  | "body"
  | "categories"
  | "url";

export type TopicField = Exclude<SearchField, "categories" | "url">;

export const SOURCE_VALUES = [
  "instagram",
  "threads",
  "naver_blog",
  "x",
  "facebook",
  "bluesky",
  "mastodon",
  "other",
] as const;

export type ItemSource = typeof SOURCE_VALUES[number];

export interface PreparedItem {
  resolved_threads_post_url?: string;
  normalized_url: string;
  url_hash: string;
  source: ItemSource;
  display_fallback: string;
  normalized_fields: Record<SearchField, string>;
  alias_concepts: Record<TopicField, string[]>;
  cue_state: "pending" | "missing" | "limited" | "available";
  cue_flags: string[];
  metadata_allowed: boolean;
}

export interface PreparedItemUpdate extends PreparedItem {
  snapshot_version: number;
}

export interface EnrichedSnapshotPatch {
  fetched_title?: string | null;
  description?: string | null;
  body_text?: string | null;
  metadata_state?: string;
  extraction_meta?: ItemExtractionMeta;
  ocr_text?: string | null;
  ocr_state?: string;
  ocr_truncated?: boolean;
}

export interface PreparedEnrichedSnapshot {
  raw_fetched_title: string | null;
  raw_description: string | null;
  raw_body_text: string | null;
  raw_ocr_text: string | null;
  extraction_meta: ItemExtractionMeta;
  ocr_truncated: boolean;
  normalized_fields: Record<SearchField, string>;
  concept_index: Record<TopicField, string[]>;
  cue_state: PreparedItem["cue_state"];
  cue_flags: string[];
}

interface AliasRule {
  id: string;
  forms: string[];
}

export type IndexItem = Partial<Record<SearchField, string | null>> & {
  processing?: boolean;
  metadata_failed?: boolean;
  ocr_failed?: boolean;
  truncated?: boolean;
};

const aliases = rules.aliases as AliasRule[];
const compounds = rules.compounds as Record<string, string[]>;
const suffixes = new Set(rules.suffixes as string[]);
export const topicFields: TopicField[] = [
  "user_title",
  "fetched_title",
  "note",
  "shared",
  "description",
  "body",
  "ocr",
];

export class InvalidItemUrlError extends Error {}

export async function prepareItem(
  body: ItemPreparationInput,
): Promise<PreparedItem> {
  const { normalizedUrl, parsed } = normalizeUrl(body.url);
  const metadataAllowed = isMetadataUrlEligible(body.url);
  const indexItem: IndexItem = {
    user_title: body.title,
    fetched_title: "",
    note: body.note,
    ocr: "",
    shared: body.shared_text,
    description: "",
    body: "",
    categories: "",
    url: normalizedUrl,
    processing: metadataAllowed,
  };
  const index = buildIndex(indexItem);
  const cue = cues(indexItem);

  return {
    normalized_url: normalizedUrl,
    url_hash: await sha256(normalizedUrl),
    source: sourceFor(parsed.hostname),
    display_fallback: displayFallback(body.shared_text, parsed.hostname),
    normalized_fields: index.fields,
    alias_concepts: index.concepts,
    cue_state: cue.state,
    cue_flags: cue.flags,
    metadata_allowed: metadataAllowed,
  };
}

export async function prepareItemUpdate(
  snapshot: ItemUpdateSnapshot,
  body: ItemUpdateInput,
  selectedCategories: ItemCategoryReference[],
): Promise<PreparedItemUpdate> {
  const { normalizedUrl, parsed } = normalizeUrl(snapshot.url);
  const metadataAllowed = isMetadataUrlEligible(snapshot.url);
  const userTitle = Object.hasOwn(body, "title")
    ? body.title
    : snapshot.user_title;
  const note = Object.hasOwn(body, "note") ? body.note : snapshot.note;
  const indexItem: IndexItem = {
    user_title: userTitle,
    fetched_title: snapshot.fetched_title,
    note,
    ocr: snapshot.active_asset?.ocr_text,
    shared: snapshot.shared_text,
    description: snapshot.description,
    body: snapshot.body_text,
    categories: selectedCategories.map((category) => category.name).join(" "),
    url: normalizedUrl,
    processing: snapshot.metadata_state === "queued" ||
      snapshot.metadata_state === "running" ||
      snapshot.ocr_state === "queued" ||
      snapshot.ocr_state === "running",
    metadata_failed: snapshot.metadata_state === "failed",
    ocr_failed: snapshot.ocr_state === "failed",
    truncated: snapshot.active_asset?.ocr_truncated === true ||
      snapshot.extraction_meta.title_truncated === true ||
      snapshot.extraction_meta.description_truncated === true ||
      snapshot.extraction_meta.body_truncated === true,
  };
  const index = buildIndex(indexItem);
  const cue = cues(indexItem);

  return {
    normalized_url: normalizedUrl,
    url_hash: await sha256(normalizedUrl),
    source: sourceFor(parsed.hostname),
    display_fallback: displayFallback(
      snapshot.shared_text ?? undefined,
      parsed.hostname,
    ),
    normalized_fields: index.fields,
    alias_concepts: index.concepts,
    cue_state: cue.state,
    cue_flags: cue.flags,
    metadata_allowed: metadataAllowed,
    snapshot_version: snapshot.version,
  };
}

export function prepareEnrichedSnapshot(
  snapshot: ItemUpdateSnapshot,
  patch: EnrichedSnapshotPatch,
): PreparedEnrichedSnapshot {
  const fetchedTitle = truncateRawField(patch.fetched_title, 300);
  const description = truncateRawField(patch.description, 4000);
  const bodyText = truncateRawField(patch.body_text, 20000);
  const changesOcr = Object.hasOwn(patch, "ocr_text") ||
    Object.hasOwn(patch, "ocr_state");
  const ocrText = truncateRawField(
    changesOcr && patch.ocr_state !== "failed" ? patch.ocr_text : null,
    20000,
  );
  const effectiveOcrText = changesOcr
    ? ocrText.value
    : snapshot.active_asset?.ocr_text ?? null;
  const effectiveOcrTruncated = changesOcr
    ? patch.ocr_truncated === true || ocrText.truncated
    : snapshot.active_asset?.ocr_truncated === true;
  const sourceExtractionMeta = patch.extraction_meta ??
    snapshot.extraction_meta;
  const extractionMeta: ItemExtractionMeta = {
    adapter_version: sourceExtractionMeta.adapter_version,
    final_url: sourceExtractionMeta.final_url,
    title_truncated: fetchedTitle.value === null
      ? snapshot.extraction_meta.title_truncated === true
      : patch.extraction_meta?.title_truncated === true ||
        fetchedTitle.truncated,
    description_truncated: description.value === null
      ? snapshot.extraction_meta.description_truncated === true
      : patch.extraction_meta?.description_truncated === true ||
        description.truncated,
    body_truncated: bodyText.value === null
      ? snapshot.extraction_meta.body_truncated === true
      : patch.extraction_meta?.body_truncated === true || bodyText.truncated,
    last_checked_at: sourceExtractionMeta.last_checked_at,
    error_code: sourceExtractionMeta.error_code,
  };
  const metadataState = patch.metadata_state ?? snapshot.metadata_state;
  const ocrState = patch.ocr_state ?? snapshot.ocr_state;
  const indexItem: IndexItem = {
    user_title: snapshot.user_title,
    fetched_title: fetchedTitle.value ?? snapshot.fetched_title,
    note: snapshot.note,
    ocr: effectiveOcrText,
    shared: snapshot.shared_text,
    description: description.value ?? snapshot.description,
    body: bodyText.value ?? snapshot.body_text,
    categories: snapshot.category_refs.map((category) => category.name).join(
      " ",
    ),
    url: normalizeUrl(snapshot.url).normalizedUrl,
    processing: metadataState === "queued" || metadataState === "running" ||
      ocrState === "queued" || ocrState === "running",
    metadata_failed: metadataState === "failed",
    ocr_failed: ocrState === "failed",
    truncated: effectiveOcrTruncated ||
      extractionMeta.title_truncated === true ||
      extractionMeta.description_truncated === true ||
      extractionMeta.body_truncated === true,
  };
  const index = buildIndex(indexItem);
  const cue = cues(indexItem);

  return {
    raw_fetched_title: fetchedTitle.value,
    raw_description: description.value,
    raw_body_text: bodyText.value,
    raw_ocr_text: ocrText.value,
    extraction_meta: extractionMeta,
    ocr_truncated: effectiveOcrTruncated,
    normalized_fields: index.fields,
    concept_index: index.concepts,
    cue_state: cue.state,
    cue_flags: cue.flags,
  };
}

export function norm(value: unknown): string {
  return String(value ?? "").normalize("NFKC").toLowerCase().replace(
    /\s+/gu,
    " ",
  ).trim();
}

function normalizeUrl(rawUrl: string): { normalizedUrl: string; parsed: URL } {
  const input = rawUrl.trim();
  const match = /^(https?):\/\/([^/?#]*)([\s\S]*)$/i.exec(input);
  if (
    rawUrl !== input || input.length === 0 || match === null ||
    /\s/u.test(input) ||
    input.includes("\\")
  ) {
    throw new InvalidItemUrlError("URL must be an HTTP or HTTPS URL.");
  }

  let parsed: URL;
  try {
    parsed = new URL(input);
  } catch {
    throw new InvalidItemUrlError("URL must be an HTTP or HTTPS URL.");
  }
  if (
    (parsed.protocol !== "http:" && parsed.protocol !== "https:") ||
    parsed.username !== "" || parsed.password !== "" ||
    parsed.hostname === ""
  ) {
    throw new InvalidItemUrlError("URL must be an HTTP or HTTPS URL.");
  }

  return {
    normalizedUrl: `${parsed.protocol}//${parsed.host}${match[3]}`,
    parsed,
  };
}

function truncateRawField(
  value: string | null | undefined,
  maximum: number,
): { value: string | null; truncated: boolean } {
  if (value === null || value === undefined) {
    return { value: null, truncated: false };
  }
  const characters = [...value];
  return characters.length > maximum
    ? { value: characters.slice(0, maximum).join(""), truncated: true }
    : { value, truncated: false };
}

// Ported without fuzzy-rule changes from the sealed rules-v2 reference engine:
// docs/관심 정보 통합 보관함/검증자료/2026-09-11-rules-v2/engine.mjs.
export function buildIndex(item: IndexItem): {
  fields: Record<SearchField, string>;
  concepts: Record<TopicField, string[]>;
} {
  const fields = activeFields(item);
  const concepts = Object.fromEntries(topicFields.map((field) => {
    const found = new Set<string>();
    for (const alias of aliases) {
      if (alias.forms.some((form) => hasTerm(fields[field], form))) {
        found.add(alias.id);
      }
    }
    for (const [form, ids] of Object.entries(compounds)) {
      if (hasTerm(fields[field], form)) {
        ids.forEach((id) => found.add(id));
      }
    }
    return [field, [...found].sort()];
  })) as Record<TopicField, string[]>;
  return { fields, concepts };
}

export function activeFields(item: IndexItem): Record<SearchField, string> {
  return Object.fromEntries(
    [
      "user_title",
      "fetched_title",
      "note",
      "ocr",
      "shared",
      "description",
      "body",
      "categories",
      "url",
    ].map((field) => [field, norm(item[field as SearchField])]),
  ) as Record<SearchField, string>;
}

export function hasTerm(text: string, term: string): boolean {
  const normalizedText = norm(text);
  const normalizedTerm = norm(term);
  let at = normalizedText.indexOf(normalizedTerm);
  while (at >= 0) {
    if (boundary(normalizedText, at, at + normalizedTerm.length)) {
      return true;
    }
    at = normalizedText.indexOf(normalizedTerm, at + 1);
  }
  return false;
}

function boundary(text: string, start: number, end: number): boolean {
  // indexOf offsets are UTF-16; the preceding character may be a surrogate pair.
  const precedingCodePoint = text.codePointAt(start - 2);
  const precedingCharacter =
    precedingCodePoint !== undefined && precedingCodePoint > 0xffff
      ? String.fromCodePoint(precedingCodePoint)
      : text[start - 1];
  if (isWordCharacter(precedingCharacter)) {
    return false;
  }
  let suffixEnd = end;
  while (suffixEnd < text.length) {
    const character = String.fromCodePoint(text.codePointAt(suffixEnd)!);
    if (!isWordCharacter(character)) {
      break;
    }
    suffixEnd += character.length;
  }
  return suffixEnd === end || suffixes.has(text.slice(end, suffixEnd));
}

function isWordCharacter(character: string | undefined): boolean {
  return character !== undefined && /[\p{L}\p{M}\p{N}_]/u.test(character);
}

export function cues(
  item: IndexItem,
): {
  state: PreparedItem["cue_state"];
  flags: string[];
} {
  const fields = activeFields(item);
  const usable = topicFields.map((field) => topicText(fields[field], field))
    .filter(Boolean);
  const text = [...new Set(usable)].join(" ");
  const letters = (text.match(/[\p{L}\p{N}]/gu) ?? []).length;
  const tokens = new Set(
    text.split(/[^\p{L}\p{M}\p{N}_]+/u).filter(Boolean),
  );
  const flags: string[] = [];
  if (genericTitle(fields.fetched_title)) {
    flags.push("generic_title");
  }
  if (item.metadata_failed) {
    flags.push("metadata_failed");
  }
  if (item.ocr_failed) {
    flags.push("ocr_failed");
  }
  if (item.truncated) {
    flags.push("truncated");
  }
  const state: PreparedItem["cue_state"] = !letters
    ? (item.processing ? "pending" : "missing")
    : (letters >= 40 && tokens.size >= 3 ? "available" : "limited");
  if (state === "limited") {
    flags.push("short_text");
  }
  return { state, flags };
}

export function topicText(text: string, field: TopicField): string {
  let normalized = norm(text);
  if (field === "fetched_title" && genericTitle(normalized)) {
    return "";
  }
  if (field !== "user_title" && field !== "note") {
    normalized = normalized.replace(
      /^.{1,150}? on (instagram|threads):\s*/u,
      "",
    );
    normalized = normalized.replace(
      /^\d[\d,]* likes?, \d[\d,]* comments? - [^:]{1,200}:\s*/u,
      "",
    );
  }
  return normalized.replace(/https?:\/\/[^\s]+/gu, " ").replace(
    /(^|\s)@[\w.]+/gu,
    " ",
  ).trim();
}

export function genericTitle(title: string): boolean {
  const normalized = norm(title);
  return /^(home|instagram|threads|네이버|naver|login|log in|로그인|page not found|access denied|error)$/u
    .test(normalized) ||
    /^.{1,100}\(@[^)]+\) on (threads|instagram)$/u.test(normalized);
}

function sourceFor(hostname: string): PreparedItem["source"] {
  if (hostname === "instagram.com" || hostname.endsWith(".instagram.com")) {
    return "instagram";
  }
  if (
    hostname === "threads.com" || hostname.endsWith(".threads.com") ||
    hostname === "threads.net" || hostname.endsWith(".threads.net")
  ) {
    return "threads";
  }
  if (hostname === "blog.naver.com" || hostname === "m.blog.naver.com") {
    return "naver_blog";
  }
  if (
    hostname === "x.com" || hostname.endsWith(".x.com") ||
    hostname === "twitter.com" || hostname.endsWith(".twitter.com")
  ) {
    return "x";
  }
  if (
    hostname === "facebook.com" || hostname.endsWith(".facebook.com") ||
    hostname === "fb.com" || hostname.endsWith(".fb.com") ||
    hostname === "fb.watch" || hostname.endsWith(".fb.watch")
  ) {
    return "facebook";
  }
  if (hostname === "bsky.app" || hostname.endsWith(".bsky.app")) {
    return "bluesky";
  }
  if (hostname === "mastodon.social" || hostname.endsWith(".mastodon.social")) {
    return "mastodon";
  }
  return "other";
}

function displayFallback(
  sharedText: string | undefined,
  hostname: string,
): string {
  const firstLine = sharedText?.split(/\r?\n/u).map((line) => line.trim()).find(
    Boolean,
  );
  return firstLine === undefined
    ? hostname
    : [...firstLine].slice(0, 80).join("");
}

async function sha256(value: string): Promise<string> {
  const bytes = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(value),
  );
  return [...new Uint8Array(bytes)].map((byte) =>
    byte.toString(16).padStart(2, "0")
  )
    .join("");
}

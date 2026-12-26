import type { PreparedAssetIndex } from "./asset-service.ts";
import { createInternalBatchHandler } from "./classification-worker.ts";
import {
  fetchMetadata,
  type MetadataErrorCode,
  type MetadataExtractionMeta,
  MetadataFetchFailure,
  type MetadataResult,
} from "./metadata-engine.ts";
import {
  type ItemUpdateSnapshot,
  prepareEnrichedSnapshot,
} from "./item-preparation.ts";
import {
  isNullableString,
  isObject,
  isPositiveInteger,
  isUuid,
  type JobBatchResult,
  type RpcFailure,
  type RpcResult,
} from "./shared.ts";

const MAX_BATCH_LIMIT = 10;
const MAX_COMMIT_RETRIES = 2;

export type MetadataFailureCode =
  | MetadataErrorCode
  | "RETRY_AFTER_EXCEEDED";

export interface MetadataJobSnapshot extends ItemUpdateSnapshot {
  id: string;
  text_revision: number;
  metadata_state: "running";
}

export interface ClaimedMetadataJob {
  job_id: string;
  lease_token: string;
  owner_id: string;
  target_revision: number;
  expected_version: number;
  budget_reserved: true;
  item: MetadataJobSnapshot;
}

export interface MetadataCompletionResult {
  fetched_title: string | null;
  description: string | null;
  body_text: string | null;
  metadata_state: "ready" | "partial";
  extraction_meta: MetadataExtractionMeta;
}

export interface CompleteMetadataCall {
  jobId: string;
  leaseToken: string;
  expectedVersion: number;
  result: MetadataCompletionResult;
  prepared: PreparedAssetIndex;
}

export interface FailMetadataCall {
  jobId: string;
  leaseToken: string;
  errorCode: MetadataFailureCode;
  retryAfterSeconds: number | null;
}

export interface MetadataGateway {
  claimMetadataJobs(limit: number): Promise<RpcResult>;
  completeMetadataJob(
    call: CompleteMetadataCall,
  ): Promise<RpcResult>;
  failMetadataJob(call: FailMetadataCall): Promise<RpcResult>;
}

export type MetadataFetcher = (url: string) => Promise<MetadataResult>;

export async function runMetadataBatch(
  gateway: MetadataGateway,
  limit: number,
  fetcher: MetadataFetcher = fetchMetadata,
): Promise<JobBatchResult> {
  const claimResult = await gateway.claimMetadataJobs(limit);
  if (claimResult.error !== null || !isClaimResult(claimResult.data)) {
    throw new Error("METADATA_CLAIM_FAILED");
  }

  const summary: JobBatchResult = {
    claimed: claimResult.data.jobs.length,
    succeeded: 0,
    discarded: 0,
    retry_scheduled: 0,
    failed: 0,
    version_conflicts: 0,
    error_codes: [],
  };
  const errorCodes = new Set<string>();

  await Promise.all(
    claimResult.data.jobs.map((job) =>
      processJob(gateway, job, fetcher, summary, errorCodes)
    ),
  );

  summary.error_codes = [...errorCodes].sort();
  return summary;
}

async function processJob(
  gateway: MetadataGateway,
  job: ClaimedMetadataJob,
  fetcher: MetadataFetcher,
  summary: JobBatchResult,
  errorCodes: Set<string>,
): Promise<void> {
  let fetched: MetadataResult;
  try {
    fetched = await fetcher(job.item.url);
  } catch (error) {
    if (error instanceof MetadataFetchFailure) {
      await reportFailure(
        gateway,
        job,
        error.code,
        error.retryAfterSeconds,
        summary,
        errorCodes,
      );
    } else {
      await reportFailure(
        gateway,
        job,
        "INTERNAL_ERROR",
        null,
        summary,
        errorCodes,
      );
    }
    return;
  }

  if (
    fetched.metadata_state !== "ready" &&
    fetched.metadata_state !== "partial"
  ) {
    await reportFailure(
      gateway,
      job,
      fetched.extraction_meta.error_code ?? "INVALID_RESULT",
      null,
      summary,
      errorCodes,
    );
    return;
  }

  const fetchedResult: MetadataCompletionResult = {
    fetched_title: fetched.fetched_title,
    description: fetched.description,
    body_text: fetched.body_text,
    metadata_state: fetched.metadata_state,
    extraction_meta: fetched.extraction_meta,
  };
  let snapshot = job.item;

  for (let retry = 0; retry <= MAX_COMMIT_RETRIES; retry++) {
    let result: MetadataCompletionResult;
    let prepared: PreparedAssetIndex;
    try {
      const enriched = prepareEnrichedSnapshot(snapshot, {
        fetched_title: fetchedResult.fetched_title,
        description: fetchedResult.description,
        body_text: fetchedResult.body_text,
        metadata_state: fetchedResult.metadata_state,
        extraction_meta: { ...fetchedResult.extraction_meta },
      });
      // A field this fetch left empty keeps its stored text and truncation flag.
      result = {
        ...fetchedResult,
        extraction_meta: {
          ...fetchedResult.extraction_meta,
          title_truncated: enriched.extraction_meta.title_truncated === true,
          description_truncated:
            enriched.extraction_meta.description_truncated === true,
          body_truncated: enriched.extraction_meta.body_truncated === true,
        },
      };
      prepared = {
        snapshot_version: snapshot.version,
        normalized_fields: enriched.normalized_fields,
        alias_concepts: enriched.concept_index,
        cue_state: enriched.cue_state,
        cue_flags: enriched.cue_flags,
      };
    } catch {
      await reportFailure(
        gateway,
        job,
        "INVALID_RESULT",
        null,
        summary,
        errorCodes,
      );
      return;
    }

    let completeResult: RpcResult;
    try {
      completeResult = await gateway.completeMetadataJob({
        jobId: job.job_id,
        leaseToken: job.lease_token,
        expectedVersion: snapshot.version,
        result,
        prepared,
      });
    } catch {
      await reportFailure(
        gateway,
        job,
        "INTERNAL_ERROR",
        null,
        summary,
        errorCodes,
      );
      return;
    }

    if (completeResult.error !== null) {
      await reportFailure(
        gateway,
        job,
        isInvalidCompletionFailure(completeResult.error)
          ? "INVALID_RESULT"
          : "INTERNAL_ERROR",
        null,
        summary,
        errorCodes,
      );
      return;
    }
    if (!isCompleteResult(completeResult.data)) {
      await reportFailure(
        gateway,
        job,
        "INTERNAL_ERROR",
        null,
        summary,
        errorCodes,
      );
      return;
    }

    if (completeResult.data.state === "succeeded") {
      summary.succeeded++;
      return;
    }
    if (completeResult.data.state === "discarded_stale") {
      summary.discarded++;
      return;
    }

    summary.version_conflicts++;
    if (retry === MAX_COMMIT_RETRIES) {
      await reportFailure(
        gateway,
        job,
        "INTERNAL_ERROR",
        null,
        summary,
        errorCodes,
      );
      return;
    }
    snapshot = completeResult.data.item;
  }
}

async function reportFailure(
  gateway: MetadataGateway,
  job: ClaimedMetadataJob,
  errorCode: MetadataFailureCode,
  retryAfterSeconds: number | null,
  summary: JobBatchResult,
  errorCodes: Set<string>,
): Promise<void> {
  errorCodes.add(errorCode);
  let failResult: RpcResult;
  try {
    failResult = await gateway.failMetadataJob({
      jobId: job.job_id,
      leaseToken: job.lease_token,
      errorCode,
      retryAfterSeconds,
    });
  } catch {
    summary.failed++;
    errorCodes.add("FAIL_RPC_UNAVAILABLE");
    return;
  }

  if (failResult.error !== null || !isFailResult(failResult.data)) {
    summary.failed++;
    errorCodes.add("FAIL_RPC_UNAVAILABLE");
    return;
  }
  switch (failResult.data.state) {
    case "retry":
      summary.retry_scheduled++;
      break;
    case "failed":
      summary.failed++;
      break;
    case "discarded_stale":
      summary.discarded++;
      break;
  }
}

export function isInternalMetadataPath(pathname: string): boolean {
  return pathname === "/v1/internal/metadata" ||
    pathname === "/library-api/v1/internal/metadata" ||
    pathname === "/functions/v1/library-api/v1/internal/metadata";
}

export function createMetadataHandler(
  gateway: MetadataGateway,
  serviceRoleKey: string,
  fetcher: MetadataFetcher = fetchMetadata,
  onBatchCompleted: (summary: JobBatchResult) => void = () => {},
): (request: Request) => Promise<Response> {
  return createInternalBatchHandler(
    serviceRoleKey,
    MAX_BATCH_LIMIT,
    async (limit) => {
      const summary = await runMetadataBatch(gateway, limit, fetcher);
      onBatchCompleted(summary);
      return summary;
    },
    "METADATA_WORKER_UNAVAILABLE",
  );
}

function isClaimResult(
  value: unknown,
): value is { jobs: ClaimedMetadataJob[] } {
  return isObject(value) && Object.keys(value).length === 1 &&
    Array.isArray(value.jobs) && value.jobs.every(isClaimedJob);
}

function isClaimedJob(value: unknown): value is ClaimedMetadataJob {
  return isObject(value) && Object.keys(value).length === 7 &&
    typeof value.job_id === "string" && isUuid(value.job_id) &&
    typeof value.lease_token === "string" &&
    isUuid(value.lease_token) &&
    typeof value.owner_id === "string" && isUuid(value.owner_id) &&
    isPositiveInteger(value.target_revision) &&
    isPositiveInteger(value.expected_version) &&
    value.budget_reserved === true && isJobSnapshot(value.item) &&
    value.target_revision === value.item.text_revision &&
    value.expected_version === value.item.version;
}

function isJobSnapshot(value: unknown): value is MetadataJobSnapshot {
  if (
    !isObject(value) || typeof value.id !== "string" ||
    !isUuid(value.id) || !isPositiveInteger(value.version) ||
    !isPositiveInteger(value.text_revision) || typeof value.url !== "string" ||
    value.url.length === 0 || value.metadata_state !== "running" ||
    typeof value.ocr_state !== "string" || !isObject(value.extraction_meta) ||
    !Array.isArray(value.category_refs) ||
    !value.category_refs.every((category) =>
      isObject(category) && typeof category.id === "string" &&
      isUuid(category.id) && typeof category.name === "string"
    ) || !isActiveAsset(value.active_asset)
  ) {
    return false;
  }
  return [
    "user_title",
    "fetched_title",
    "shared_text",
    "description",
    "body_text",
    "note",
  ].every((key) => isNullableString(value[key]));
}

function isActiveAsset(value: unknown): boolean {
  return value === null ||
    (isObject(value) &&
      (!Object.hasOwn(value, "ocr_text") || isNullableString(value.ocr_text)) &&
      (!Object.hasOwn(value, "ocr_truncated") ||
        typeof value.ocr_truncated === "boolean"));
}

function isCompleteResult(value: unknown): value is
  | { state: "succeeded"; item: Record<string, unknown> }
  | { state: "version_conflict"; item: MetadataJobSnapshot }
  | { state: "discarded_stale" } {
  if (!isObject(value) || typeof value.state !== "string") {
    return false;
  }
  if (value.state === "discarded_stale") {
    return Object.keys(value).length === 1;
  }
  if (value.state === "succeeded") {
    return Object.keys(value).length === 2 && isObject(value.item);
  }
  return value.state === "version_conflict" &&
    Object.keys(value).length === 2 && isJobSnapshot(value.item);
}

function isFailResult(value: unknown): value is
  | { state: "retry"; next_run_at: string }
  | { state: "failed" | "discarded_stale" } {
  if (!isObject(value) || typeof value.state !== "string") {
    return false;
  }
  if (value.state === "retry") {
    return Object.keys(value).length === 2 &&
      typeof value.next_run_at === "string";
  }
  return (value.state === "failed" || value.state === "discarded_stale") &&
    Object.keys(value).length === 1;
}

function isInvalidCompletionFailure(error: RpcFailure): boolean {
  return error.code === "P0001" &&
    ["INVALID_METADATA_RESULT", "INVALID_PREPARED"].includes(
      error.message ?? "",
    );
}

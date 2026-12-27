// Shapes and checks that every module of this function needs.
export const MAX_POSTGRES_INTEGER = 2_147_483_647;
const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export interface RpcFailure {
  code?: string;
  message?: string;
}

export interface RpcResult {
  data: unknown;
  error: RpcFailure | null;
}

export interface JobBatchResult {
  claimed: number;
  succeeded: number;
  discarded: number;
  retry_scheduled: number;
  failed: number;
  version_conflicts: number;
  error_codes: string[];
}

export function isRpcGuard(error: RpcFailure, message: string): boolean {
  return error.code === "P0001" && error.message === message;
}

export function isPositiveInteger(value: unknown): value is number {
  return Number.isInteger(value) && (value as number) >= 1 &&
    (value as number) <= MAX_POSTGRES_INTEGER;
}

export function isNullableString(value: unknown): value is string | null {
  return value === null || typeof value === "string";
}

export function isObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

export function isUuid(value: string): boolean {
  return UUID_PATTERN.test(value);
}

/** Matches an internal job path with and without the gateway's prefixes. */
export function isInternalPath(pathname: string, job: string): boolean {
  return ["", "/library-api", "/functions/v1/library-api"].some((prefix) =>
    pathname === `${prefix}/v1/internal/${job}`
  );
}

export async function sha256Hex(value: string): Promise<string> {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(value),
  );
  return Array.from(
    new Uint8Array(digest),
    (byte) => byte.toString(16).padStart(2, "0"),
  ).join("");
}

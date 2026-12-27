export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly retryable = false,
  ) {
    super(message);
  }
}

export async function readJson(
  request: Request,
  maxBytes: number,
): Promise<unknown> {
  const bodyText = await readJsonText(request, maxBytes);
  try {
    return JSON.parse(bodyText);
  } catch {
    throw invalidJsonError();
  }
}

export async function readJsonText(
  request: Request,
  maxBytes: number,
): Promise<string> {
  const contentType = request.headers.get("content-type");
  const mediaType = contentType?.split(";", 1)[0].trim().toLowerCase();
  if (mediaType !== "application/json") {
    throw new ApiError(
      415,
      "UNSUPPORTED_MEDIA_TYPE",
      "Content-Type must be application/json.",
    );
  }

  const contentLength = request.headers.get("content-length");
  if (contentLength !== null) {
    if (!/^\d+$/.test(contentLength.trim())) {
      throw new ApiError(
        400,
        "INVALID_CONTENT_LENGTH",
        "Content-Length is invalid.",
      );
    }
    if (Number(contentLength) > maxBytes) {
      throw payloadTooLargeError(maxBytes);
    }
  }

  const body = request.body;
  if (body === null) {
    throw invalidJsonError();
  }

  const reader = body.getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  let byteCount = 0;
  let bodyText = "";

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      byteCount += value.byteLength;
      if (byteCount > maxBytes) {
        try {
          await reader.cancel();
        } catch {
          // The size violation takes precedence over transport cleanup errors.
        }
        throw payloadTooLargeError(maxBytes);
      }
      bodyText += decoder.decode(value, { stream: true });
    }
    bodyText += decoder.decode();
  } catch (error) {
    if (error instanceof ApiError) {
      throw error;
    }
    throw invalidJsonError();
  } finally {
    reader.releaseLock();
  }

  return bodyText;
}

function invalidJsonError(): ApiError {
  return new ApiError(400, "INVALID_JSON", "Request body must be valid JSON.");
}

function payloadTooLargeError(maxBytes: number): ApiError {
  return new ApiError(
    413,
    "PAYLOAD_TOO_LARGE",
    `Request body must not exceed ${maxBytes} bytes.`,
  );
}

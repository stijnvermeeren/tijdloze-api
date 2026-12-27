import {
  GetObjectCommand,
  NoSuchKey,
  PutObjectCommand,
  S3Client,
} from "@aws-sdk/client-s3";
import type {
  APIGatewayProxyEventV2,
  APIGatewayProxyStructuredResultV2,
} from "aws-lambda";

const s3 = new S3Client({});
const releaseGroupPath = /^\/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\.jpg$/i;
const COVER_REFRESH_INTERVAL_MS = 30 * 24 * 60 * 60 * 1000;
const COVER_CACHE_CONTROL = "public, max-age=3600, must-revalidate";

type CoverResponse = {
  status: number;
  contentType: string | null;
  image?: Uint8Array;
};

function response(
  statusCode: number,
  headers: Record<string, string>,
  body = "",
  isBase64Encoded = false,
): APIGatewayProxyStructuredResultV2 {
  return { statusCode, headers, body, isBase64Encoded };
}

function imageResponse(body: Uint8Array, contentType: string): APIGatewayProxyStructuredResultV2 {
  return response(
    200,
    {
      "content-type": contentType,
      "cache-control": COVER_CACHE_CONTROL,
    },
    Buffer.from(body).toString("base64"),
    true,
  );
}

async function fetchCover(releaseGroupId: string): Promise<CoverResponse | undefined> {
  const url = `https://coverartarchive.org/release-group/${releaseGroupId}/front-250`;
  const headers = {
    "User-Agent": "tijdloze.rocks cover service (https://tijdloze.rocks)",
    Accept: "image/*",
  };

  for (let attempt = 1; attempt <= 2; attempt += 1) {
    try {
      const source = await fetch(url, {
        headers,
        signal: AbortSignal.timeout(7000),
      });
      const contentType = source.headers.get("content-type")?.split(";")[0] ?? null;
      if (source.status < 200 || source.status >= 300) {
        await source.body?.cancel();
        return { status: source.status, contentType };
      }

      const image = new Uint8Array(await source.arrayBuffer());
      return { status: source.status, contentType, image };
    } catch (error) {
      console.error(`Cover Art Archive fetch attempt ${attempt} failed for ${releaseGroupId}`, error);
      if (attempt < 2) {
        await new Promise((resolve) => setTimeout(resolve, 250));
      }
    }
  }

  return undefined;
}

export async function handler(event: APIGatewayProxyEventV2): Promise<APIGatewayProxyStructuredResultV2> {
  if (event.requestContext.http.method !== "GET") {
    return response(405, { allow: "GET", "cache-control": "no-store" });
  }

  const match = releaseGroupPath.exec(event.rawPath);
  if (!match) {
    return response(400, { "cache-control": "no-store" }, "Expected /<release-group-id>.jpg");
  }

  const bucket = process.env.COVER_BUCKET;
  if (!bucket) {
    throw new Error("COVER_BUCKET environment variable is not configured");
  }

  const releaseGroupId = match[1].toLowerCase();
  const key = `${releaseGroupId}.jpg`;

  try {
    const storedCover = await s3.send(new GetObjectCommand({ Bucket: bucket, Key: key }));
    if (!storedCover.Body) {
      throw new Error(`S3 returned an empty body for cached cover ${key}`);
    }
    const cachedImage = await storedCover.Body.transformToByteArray();
    const age = storedCover.LastModified
      ? Date.now() - storedCover.LastModified.getTime()
      : Number.POSITIVE_INFINITY;
    if (age >= 0 && age < COVER_REFRESH_INTERVAL_MS) {
      return imageResponse(cachedImage, storedCover.ContentType ?? "image/jpeg");
    }
  } catch (error) {
    if (!(error instanceof NoSuchKey)) {
      throw error;
    }
  }

  const source = await fetchCover(releaseGroupId);
  if (!source) {
    return response(502, { "cache-control": "no-store" }, "Cover source unavailable");
  }

  if (source.status === 404) {
    return response(404, { "cache-control": "no-store" });
  }
  if (source.status < 200 || source.status >= 300) {
    console.error(`Cover Art Archive returned HTTP ${source.status} for ${releaseGroupId}`);
    return response(502, { "cache-control": "no-store" }, "Cover source unavailable");
  }

  if (!source.contentType?.startsWith("image/")) {
    console.error(`Cover Art Archive returned non-image content for ${releaseGroupId}`);
    return response(502, { "cache-control": "no-store" }, "Cover source returned invalid content");
  }

  const image = source.image;
  if (!image) {
    throw new Error(`Cover Art Archive returned no image body for ${releaseGroupId}`);
  }

  await s3.send(new PutObjectCommand({
    Bucket: bucket,
    Key: key,
    Body: image,
    ContentType: source.contentType,
    CacheControl: COVER_CACHE_CONTROL,
  }));
  return imageResponse(image, source.contentType);
}

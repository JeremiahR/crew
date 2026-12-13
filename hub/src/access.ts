import { base64UrlDecode, timingSafeStringEqual } from "./crypto.js";

const JWKS_CACHE_TTL_SECONDS = 300;
const MAX_JWKS_BODY_BYTES = 256 * 1024;
const LOOPBACK_REDIRECT_RE = /^http:\/\/127\.0\.0\.1:([1-9]\d{3,4})\/callback$/;
const TEAM_DOMAIN_RE = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$/i;

interface JwtHeader {
  alg?: unknown;
  kid?: unknown;
}

interface JwtPayload {
  aud?: unknown;
  email?: unknown;
  exp?: unknown;
  nbf?: unknown;
  iss?: unknown;
}

interface JwksDocument {
  keys: JsonWebKey[];
}

export function validateRedirectUri(raw: string | null): string | null {
  if (!raw) return null;

  if (raw === "crew://auth") {
    return raw;
  }

  const match = LOOPBACK_REDIRECT_RE.exec(raw);
  if (!match) return null;

  const portStr = match[1]!;
  const port = Number(portStr);
  if (!Number.isInteger(port) || port < 1024 || port > 65535) {
    return null;
  }

  try {
    const parsed = new URL(raw);
    if (
      parsed.protocol !== "http:" ||
      parsed.hostname !== "127.0.0.1" ||
      parsed.port !== portStr ||
      parsed.username !== "" ||
      parsed.password !== "" ||
      parsed.pathname !== "/callback" ||
      parsed.search !== "" ||
      parsed.hash !== ""
    ) {
      return null;
    }
    return raw;
  } catch {
    return null;
  }
}

export function normalizeTeamDomain(raw: string | undefined): string | null {
  if (!raw) return null;
  const trimmed = raw.trim().replace(/^https:\/\//i, "").replace(/\/+$/, "");
  if (!TEAM_DOMAIN_RE.test(trimmed)) {
    return null;
  }
  return trimmed.toLowerCase();
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function decodeJwtJsonPart<T>(segment: string): T | null {
  try {
    const bytes = base64UrlDecode(segment);
    const parsed: unknown = JSON.parse(new TextDecoder().decode(bytes));
    if (!isPlainObject(parsed)) return null;
    return parsed as T;
  } catch {
    return null;
  }
}

function parseJwksDocument(raw: unknown): JwksDocument | null {
  if (!isPlainObject(raw) || !Array.isArray(raw.keys)) {
    return null;
  }
  const keys = raw.keys.filter((item): item is JsonWebKey => isPlainObject(item));
  return { keys };
}

async function readBoundedResponseText(
  response: Response,
  maxBytes: number,
): Promise<string | null> {
  if (!response.body) {
    return "";
  }
  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        return null;
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }

  const combined = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(combined);
}

function getDefaultCache(): Cache | null {
  if (typeof caches !== "undefined" && caches && "default" in caches) {
    return (caches as CacheStorage & { default: Cache }).default;
  }
  return null;
}

async function fetchJwks(
  jwksUrl: string,
  ctx: ExecutionContext,
  fetchFn: typeof fetch,
  bypassCache: boolean,
  cacheOverride?: Cache | null,
): Promise<JwksDocument | null> {
  const activeCache = cacheOverride !== undefined ? cacheOverride : getDefaultCache();
  const cache = !bypassCache ? activeCache : null;
  const cacheKey = new Request(jwksUrl, { method: "GET" });

  if (cache) {
    try {
      const cached = await cache.match(cacheKey);
      if (cached) {
        const text = await readBoundedResponseText(cached, MAX_JWKS_BODY_BYTES);
        if (text !== null) {
          const parsed = parseJwksDocument(JSON.parse(text));
          if (parsed) return parsed;
        }
      }
    } catch {
      // Ignore cache errors and fall through to origin fetch.
    }
  }

  let response: Response;
  try {
    response = await fetchFn(jwksUrl, {
      method: "GET",
      headers: { Accept: "application/json" },
      cf: {
        cacheTtl: bypassCache ? 0 : JWKS_CACHE_TTL_SECONDS,
        cacheEverything: !bypassCache,
      },
    } as RequestInit);
  } catch (error) {
    console.error(
      JSON.stringify({
        message: "jwks fetch failed",
        url: jwksUrl,
        error: error instanceof Error ? error.message : String(error),
      }),
    );
    return null;
  }

  if (!response.ok) {
    console.error(
      JSON.stringify({
        message: "jwks fetch returned non-ok status",
        url: jwksUrl,
        status: response.status,
      }),
    );
    return null;
  }

  const bodyText = await readBoundedResponseText(response, MAX_JWKS_BODY_BYTES);
  if (bodyText === null) {
    return null;
  }

  let parsed: JwksDocument | null = null;
  try {
    parsed = parseJwksDocument(JSON.parse(bodyText));
  } catch {
    return null;
  }
  if (!parsed) {
    return null;
  }

  if (activeCache) {
    const cacheResponse = new Response(bodyText, {
      status: 200,
      headers: {
        "Content-Type": "application/json",
        "Cache-Control": `public, max-age=${JWKS_CACHE_TTL_SECONDS}`,
      },
    });
    ctx.waitUntil(
      activeCache.put(cacheKey, cacheResponse).catch((error: unknown) => {
        console.error(
          JSON.stringify({
            message: "jwks cache put failed",
            error: error instanceof Error ? error.message : String(error),
          }),
        );
      }),
    );
  }

  return parsed;
}

function selectCandidateKeys(
  keys: JsonWebKey[],
  kid: string | undefined,
): JsonWebKey[] {
  return keys.filter((key) => {
    if (key.kty !== "RSA") return false;
    if (key.use !== undefined && key.use !== "sig") return false;
    if (key.alg !== undefined && key.alg !== "RS256") return false;
    if (kid !== undefined) {
      return (key as JsonWebKey & { kid?: string }).kid === kid;
    }
    return true;
  });
}

async function verifySignatureWithCandidates(
  candidates: JsonWebKey[],
  signingInput: Uint8Array,
  signatureBytes: Uint8Array,
): Promise<boolean> {
  for (const jwk of candidates) {
    try {
      const cryptoKey = await crypto.subtle.importKey(
        "jwk",
        jwk,
        { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
        false,
        ["verify"],
      );
      const valid = await crypto.subtle.verify(
        "RSASSA-PKCS1-v1_5",
        cryptoKey,
        signatureBytes,
        signingInput,
      );
      if (valid) return true;
    } catch {
      // Try next candidate key if import/verify fails on this JWK.
    }
  }
  return false;
}

async function matchesAudience(audClaim: unknown, expectedAud: string): Promise<boolean> {
  if (typeof audClaim === "string") {
    return timingSafeStringEqual(audClaim, expectedAud);
  }
  if (Array.isArray(audClaim)) {
    for (const item of audClaim) {
      if (typeof item === "string" && (await timingSafeStringEqual(item, expectedAud))) {
        return true;
      }
    }
  }
  return false;
}

export interface VerifyAccessOptions {
  nowSeconds: number;
  fetchFn?: typeof fetch;
  cache?: Cache | null;
}

export async function verifyAccessJwt(
  jwt: string,
  env: Pick<Env, "CF_ACCESS_TEAM_DOMAIN" | "CF_ACCESS_AUD">,
  ctx: ExecutionContext,
  options: VerifyAccessOptions,
): Promise<{ email: string } | null> {
  const teamDomain = normalizeTeamDomain(env.CF_ACCESS_TEAM_DOMAIN);
  const expectedAud = env.CF_ACCESS_AUD?.trim();
  if (!teamDomain || !expectedAud) {
    console.error(
      JSON.stringify({
        message: "cloudflare access configuration missing",
        hasTeamDomain: Boolean(teamDomain),
        hasAud: Boolean(expectedAud),
      }),
    );
    return null;
  }

  const parts = jwt.split(".");
  if (parts.length !== 3 || !parts[0] || !parts[1] || !parts[2]) {
    return null;
  }
  const [headerB64, payloadB64, signatureB64] = parts as [string, string, string];

  const header = decodeJwtJsonPart<JwtHeader>(headerB64);
  const payload = decodeJwtJsonPart<JwtPayload>(payloadB64);
  if (!header || !payload) {
    return null;
  }

  if (header.alg !== "RS256") {
    return null;
  }
  if (
    header.kid !== undefined &&
    (typeof header.kid !== "string" || header.kid.length === 0)
  ) {
    return null;
  }

  if (
    typeof payload.exp !== "number" ||
    !Number.isFinite(payload.exp) ||
    payload.exp <= options.nowSeconds
  ) {
    return null;
  }

  if (payload.nbf !== undefined) {
    if (
      typeof payload.nbf !== "number" ||
      !Number.isFinite(payload.nbf) ||
      payload.nbf > options.nowSeconds
    ) {
      return null;
    }
  }

  if (payload.iss !== undefined) {
    if (
      typeof payload.iss !== "string" ||
      payload.iss.replace(/\/+$/, "").toLowerCase() !== `https://${teamDomain}`
    ) {
      return null;
    }
  }

  if (!(await matchesAudience(payload.aud, expectedAud))) {
    return null;
  }

  if (typeof payload.email !== "string" || payload.email.trim().length === 0) {
    return null;
  }
  const email = payload.email.trim().toLowerCase();

  let signatureBytes: Uint8Array;
  try {
    signatureBytes = base64UrlDecode(signatureB64);
  } catch {
    return null;
  }

  const signingInput = new TextEncoder().encode(`${headerB64}.${payloadB64}`);
  const jwksUrl = `https://${teamDomain}/cdn-cgi/access/certs`;
  const fetchFn = options.fetchFn ?? fetch;

  let jwks = await fetchJwks(jwksUrl, ctx, fetchFn, false, options.cache);
  if (!jwks) {
    return null;
  }

  let candidates = selectCandidateKeys(jwks.keys, header.kid);

  // If a specific kid was not found in the cached JWKS, bypass cache once to handle key rotation.
  if (candidates.length === 0 && header.kid !== undefined) {
    jwks = await fetchJwks(jwksUrl, ctx, fetchFn, true, options.cache);
    if (!jwks) {
      return null;
    }
    candidates = selectCandidateKeys(jwks.keys, header.kid);
  }

  if (candidates.length === 0) {
    return null;
  }

  const verified = await verifySignatureWithCandidates(
    candidates,
    signingInput,
    signatureBytes,
  );
  if (!verified) {
    return null;
  }

  return { email };
}

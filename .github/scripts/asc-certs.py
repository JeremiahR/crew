#!/usr/bin/env python3
"""Manage ephemeral App Store Connect certificates created by CI runs.

GitHub Actions runners start with an empty keychain, so `xcodebuild` with
`-allowProvisioningUpdates` mints new "Created via API" certificates on every
run and loses their private keys when the runner shuts down. Without cleanup,
the Apple Developer account hits its maximum certificate limit after a few
builds.

Commands:
  prune-api  Delete orphaned "Created via API" dev/distribution certs and
             record remaining certificate IDs in --snapshot.
  cleanup    Delete any certificate IDs created after --snapshot was taken.
"""

import argparse
import base64
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request

API_BASE = "https://api.appstoreconnect.apple.com/v1"
EPHEMERAL_TYPES = {
    "DEVELOPMENT",
    "IOS_DEVELOPMENT",
    "DISTRIBUTION",
    "IOS_DISTRIBUTION",
}


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def der_ecdsa_to_p1363(der: bytes, size: int = 32) -> bytes:
    """Convert ASN.1 DER ECDSA signature (SEQUENCE { INTEGER r, INTEGER s }) to raw r||s."""
    idx = 0
    if len(der) < 6 or der[idx] != 0x30:
        raise ValueError("Invalid DER signature: expected SEQUENCE")
    idx += 1
    seq_len = der[idx]
    idx += 1
    if seq_len & 0x80:
        nbytes = seq_len & 0x7F
        idx += nbytes

    def read_int(pos: int) -> tuple[bytes, int]:
        if der[pos] != 0x02:
            raise ValueError("Invalid DER signature: expected INTEGER")
        pos += 1
        length = der[pos]
        pos += 1
        if length & 0x80:
            nbytes = length & 0x7F
            length = int.from_bytes(der[pos : pos + nbytes], "big")
            pos += nbytes
        raw = der[pos : pos + length]
        pos += length
        raw = raw.lstrip(b"\x00")
        if len(raw) > size:
            raise ValueError(f"ECDSA integer too large: {len(raw)} > {size}")
        return raw.rjust(size, b"\x00"), pos

    r, idx = read_int(idx)
    s, idx = read_int(idx)
    return r + s


def make_jwt(key_id: str, issuer_id: str, key_path: str) -> str:
    now = int(time.time())
    header = b64url(
        json.dumps({"alg": "ES256", "kid": key_id, "typ": "JWT"}, separators=(",", ":")).encode("utf-8")
    )
    payload = b64url(
        json.dumps(
            {"iss": issuer_id, "iat": now - 10, "exp": now + 600, "aud": "appstoreconnect-v1"},
            separators=(",", ":"),
        ).encode("utf-8")
    )
    signing_input = f"{header}.{payload}".encode("ascii")
    proc = subprocess.run(
        ["openssl", "dgst", "-sha256", "-sign", key_path],
        input=signing_input,
        capture_output=True,
        check=True,
    )
    sig = b64url(der_ecdsa_to_p1363(proc.stdout, 32))
    return f"{header}.{payload}.{sig}"


def api_request(method: str, url: str, token: str) -> dict | None:
    req = urllib.request.Request(
        url,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            body = resp.read()
            return json.loads(body) if body else None
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"ASC API {method} {url} failed ({exc.code}): {detail}") from exc


def list_certificates(token: str) -> list[dict]:
    certs: list[dict] = []
    url: str | None = f"{API_BASE}/certificates?limit=200"
    while url:
        page = api_request("GET", url, token) or {}
        certs.extend(page.get("data", []))
        url = (page.get("links") or {}).get("next")
    return certs


def delete_certificate(cert_id: str, token: str) -> None:
    api_request("DELETE", f"{API_BASE}/certificates/{cert_id}", token)


def is_api_created_ephemeral(cert: dict) -> bool:
    attrs = cert.get("attributes") or {}
    cert_type = attrs.get("certificateType", "")
    if cert_type not in EPHEMERAL_TYPES:
        return False
    name = (attrs.get("name") or "") + " " + (attrs.get("displayName") or "")
    return "Created via API" in name


def describe(cert: dict) -> str:
    attrs = cert.get("attributes") or {}
    return (
        f"{cert.get('id')} type={attrs.get('certificateType')} "
        f"name={attrs.get('name')!r} display={attrs.get('displayName')!r} "
        f"exp={attrs.get('expirationDate')}"
    )


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["prune-api", "cleanup"])
    parser.add_argument("--key", required=True, help="Path to AuthKey .p8 file")
    parser.add_argument("--snapshot", required=True, help="Path to JSON snapshot of cert IDs")
    args = parser.parse_args()

    key_id = os.environ["ASC_KEY_ID"]
    issuer_id = os.environ["ASC_ISSUER_ID"]
    token = make_jwt(key_id, issuer_id, args.key)

    if args.command == "prune-api":
        certs = list_certificates(token)
        print(f"Found {len(certs)} certificate(s) before build:")
        kept_ids: list[str] = []
        for cert in certs:
            print("  ", describe(cert))
            if is_api_created_ephemeral(cert):
                print(f"   -> revoking orphaned CI cert {cert['id']}")
                delete_certificate(cert["id"], token)
            else:
                kept_ids.append(cert["id"])
        with open(args.snapshot, "w", encoding="utf-8") as fh:
            json.dump(kept_ids, fh)
        print(f"Kept {len(kept_ids)} non-CI certificate(s).")
        return 0

    if args.command == "cleanup":
        if not os.path.exists(args.snapshot):
            print("No snapshot file found; skipping cleanup.")
            return 0
        with open(args.snapshot, encoding="utf-8") as fh:
            before_ids = set(json.load(fh))
        certs = list_certificates(token)
        revoked = 0
        for cert in certs:
            if cert["id"] not in before_ids:
                print(f"Revoking ephemeral cert created by this run: {describe(cert)}")
                delete_certificate(cert["id"], token)
                revoked += 1
        print(f"Cleaned up {revoked} ephemeral certificate(s).")
        return 0

    return 1


if __name__ == "__main__":
    sys.exit(main())

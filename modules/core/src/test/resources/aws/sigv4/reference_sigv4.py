#!/usr/bin/env python3
"""Independent SigV4 reference used to cross-check aws-sigv4-vectors.json (documentation only).

Not executed by the build. Python standard library only. It reproduced every one of the 13 signed
expected signatures in aws-sigv4-vectors.json when the vectors were brought into this directory
for Phase 7 (domain-engineer, 2026-11-28; `host` passed as the first header, as the signer adds it).
The vectors use the AWS documentation EXAMPLE credentials, which are public and not secrets.
Usage: sign(method, raw_path, raw_query, [(name, value)], body_bytes, access_key,
secret_key, session_token_or_None, region, service, amz_date, s3=False).
"""
import hashlib
import hmac
from urllib.parse import quote, unquote


def _h(b):
    return hashlib.sha256(b).hexdigest()


def _mac(k, s):
    return hmac.new(k, s.encode("utf-8"), hashlib.sha256).digest()


def _enc(s, keep_slash=False):
    return quote(s, safe="-_.~" + ("/" if keep_slash else ""))


def canonical_uri(path, s3):
    path = path or "/"
    if s3:
        return _enc(unquote(path), keep_slash=True)
    return "/".join(_enc(seg) for seg in path.split("/"))


def canonical_query(q):
    pairs = []
    for kv in (q or "").split("&"):
        if not kv:
            continue
        k, v = kv.split("=", 1) if "=" in kv else (kv, "")
        pairs.append((_enc(unquote(k)), _enc(unquote(v))))
    return "&".join(f"{k}={v}" for k, v in sorted(pairs))


def sign(method, path, query, headers, body, ak, sk, token, region, service, amz_date, s3=False):
    date = amz_date[:8]
    hs = list(headers) + [("x-amz-date", amz_date)]
    if token:
        hs.append(("x-amz-security-token", token))
    if s3:
        hs.append(("x-amz-content-sha256", _h(body)))
    norm = {}
    for k, v in hs:
        norm.setdefault(k.lower().strip(), []).append(" ".join(v.strip().split()))
    keys = sorted(norm)
    canonical_headers = "".join(f"{k}:{','.join(norm[k])}\n" for k in keys)
    signed_headers = ";".join(keys)
    request = "\n".join(
        [method, canonical_uri(path, s3), canonical_query(query), canonical_headers,
         signed_headers, _h(body)]
    )
    scope = f"{date}/{region}/{service}/aws4_request"
    to_sign = "\n".join(["AWS4-HMAC-SHA256", amz_date, scope, _h(request.encode())])
    key = _mac(("AWS4" + sk).encode(), date)
    for part in (region, service, "aws4_request"):
        key = _mac(key, part)
    signature = hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()
    return request, to_sign, signature

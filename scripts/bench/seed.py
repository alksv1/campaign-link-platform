#!/usr/bin/env python3
"""Seed an ACTIVE campaign and ACTIVE tracking links for wrk benchmarks."""

from __future__ import annotations

import argparse
import datetime
import http.client
import json
import pathlib
import sys
import time
import urllib.parse

CHANNELS = ("douyin", "wechat", "weibo", "xiaohongshu")


class KeepAliveJsonClient:
    """Minimal HTTP/1.1 keep-alive JSON client using only Python stdlib."""

    def __init__(self, base_url: str, timeout: float = 15.0) -> None:
        parsed = urllib.parse.urlsplit(base_url.rstrip("/"))
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"Invalid --base-url: {base_url!r}")

        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.timeout = timeout
        self._conn: http.client.HTTPConnection | None = None

    def _connect(self) -> http.client.HTTPConnection:
        if self._conn is None:
            if self.scheme == "https":
                self._conn = http.client.HTTPSConnection(
                    self.host, self.port, timeout=self.timeout
                )
            else:
                self._conn = http.client.HTTPConnection(
                    self.host, self.port, timeout=self.timeout
                )
        return self._conn

    def close(self) -> None:
        if self._conn is not None:
            try:
                self._conn.close()
            finally:
                self._conn = None

    def request_json(
        self,
        method: str,
        path: str,
        payload: dict | None = None,
        retry_on_disconnect: bool | None = None,
    ) -> tuple[int, dict | list | None, str]:
        method_upper = method.upper()
        if retry_on_disconnect is None:
            allow_retry = method_upper != "POST"
        else:
            if retry_on_disconnect and method_upper == "POST":
                raise ValueError(
                    f"Automatic retry is forbidden for non-idempotent {method_upper} ({path})"
                )
            allow_retry = retry_on_disconnect

        full_path = f"{self.base_path}{path}"
        body_bytes: bytes | None = None
        headers = {
            "Accept": "application/json",
            "Connection": "keep-alive",
        }
        if payload is not None:
            body_bytes = json.dumps(payload, separators=(",", ":")).encode("utf-8")
            headers["Content-Type"] = "application/json"

        attempts = 2 if allow_retry else 1
        last_exc: Exception | None = None
        for attempt in range(attempts):
            conn = self._connect()
            try:
                conn.request(method_upper, full_path, body=body_bytes, headers=headers)
                resp = conn.getresponse()
                raw_bytes = resp.read()
                status = resp.status
                connection_hdr = (resp.getheader("Connection") or "").lower()
                if resp.will_close or "close" in connection_hdr:
                    self.close()
                raw_text = raw_bytes.decode("utf-8", errors="replace")
                parsed_json = None
                if raw_text.strip():
                    try:
                        parsed_json = json.loads(raw_text)
                    except json.JSONDecodeError:
                        parsed_json = None
                return status, parsed_json, raw_text
            except (
                http.client.RemoteDisconnected,
                http.client.BadStatusLine,
                http.client.CannotSendRequest,
                ConnectionResetError,
                BrokenPipeError,
            ) as exc:
                last_exc = exc
                self.close()
                if attempt + 1 >= attempts:
                    raise
            except (TimeoutError, OSError, http.client.HTTPException):
                self.close()
                raise

        assert last_exc is not None
        raise last_exc


def wait_for_health(client: KeepAliveJsonClient, timeout_seconds: int) -> dict:
    deadline = time.monotonic() + timeout_seconds
    last_error = "no response yet"
    while time.monotonic() < deadline:
        try:
            status, body, raw = client.request_json("GET", "/actuator/health")
            if status == 200 and isinstance(body, dict) and body.get("status") == "UP":
                return body
            last_error = f"HTTP {status}: {raw[:200]}"
        except Exception as exc:  # noqa: BLE001
            last_error = str(exc)
            client.close()
        time.sleep(1.0)
    raise RuntimeError(
        f"Timed out after {timeout_seconds}s waiting for /actuator/health UP "
        f"(last error: {last_error})"
    )


def create_active_campaign(client: KeepAliveJsonClient) -> tuple[int, str]:
    timestamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    campaign_name = f"Bench Campaign {timestamp}"

    try:
        status, body, raw = client.request_json(
            "POST",
            "/api/campaigns",
            {"name": campaign_name, "status": "ACTIVE"},
            retry_on_disconnect=False,
        )
    except (http.client.HTTPException, OSError) as exc:
        raise RuntimeError(
            f"Network error during POST /api/campaigns (retry disabled): {exc}"
        ) from exc
    if status != 201 or not isinstance(body, dict) or "id" not in body:
        raise RuntimeError(
            f"Failed to create campaign: HTTP {status}, body={raw[:300]}"
        )

    campaign_id = int(body["id"])
    if body.get("status") != "ACTIVE":
        put_status, put_body, put_raw = client.request_json(
            "PUT",
            f"/api/campaigns/{campaign_id}",
            {"name": campaign_name, "status": "ACTIVE"},
        )
        if (
            put_status != 200
            or not isinstance(put_body, dict)
            or put_body.get("status") != "ACTIVE"
        ):
            raise RuntimeError(
                f"Failed to activate campaign {campaign_id}: "
                f"HTTP {put_status}, body={put_raw[:300]}"
            )

    return campaign_id, campaign_name


def seed_tracking_links(
    client: KeepAliveJsonClient,
    campaign_id: int,
    count: int,
    target_url_prefix: str,
    hot_meta_count: int = 100,
) -> tuple[list[str], int, list[dict[str, int | str]]]:
    short_codes: list[str] = []
    hot_links: list[dict[str, int | str]] = []
    effective_hot_meta_count = min(max(hot_meta_count, 0), count)
    activated_via_patch = 0
    prefix = target_url_prefix.rstrip("/")

    for idx in range(count):
        channel = CHANNELS[idx % len(CHANNELS)]
        target_url = f"{prefix}/{idx + 1}?utm_source={channel}&bench=1"
        try:
            status, body, raw = client.request_json(
                "POST",
                f"/api/campaigns/{campaign_id}/tracking-links",
                {
                    "channel": channel,
                    "targetUrl": target_url,
                    "status": "ACTIVE",
                },
                retry_on_disconnect=False,
            )
        except (http.client.HTTPException, OSError) as exc:
            raise RuntimeError(
                f"Network error during POST /api/campaigns/{campaign_id}/tracking-links "
                f"(#{idx + 1}, retry disabled): {exc}"
            ) from exc
        if status != 201 or not isinstance(body, dict):
            raise RuntimeError(
                f"Failed to create tracking link #{idx + 1}: "
                f"HTTP {status}, body={raw[:300]}"
            )

        link_id = body.get("id")
        short_code = body.get("shortCode")
        if not link_id or not short_code:
            raise RuntimeError(
                f"Unexpected tracking link response #{idx + 1}: {raw[:300]}"
            )

        if body.get("status") != "ACTIVE":
            patch_status, patch_body, patch_raw = client.request_json(
                "PATCH",
                f"/api/tracking-links/{int(link_id)}/status",
                {"status": "ACTIVE"},
            )
            if (
                patch_status != 200
                or not isinstance(patch_body, dict)
                or patch_body.get("status") != "ACTIVE"
            ):
                raise RuntimeError(
                    f"Failed to activate tracking link {link_id}: "
                    f"HTTP {patch_status}, body={patch_raw[:300]}"
                )
            activated_via_patch += 1

        short_code_str = str(short_code)
        short_codes.append(short_code_str)
        if len(hot_links) < effective_hot_meta_count:
            hot_links.append({"id": int(link_id), "shortCode": short_code_str})

    return short_codes, activated_via_patch, hot_links


def extract_tracking_link_count(
    body: dict | list | None,
    campaign_id: int,
    raw: str,
) -> int:
    if isinstance(body, dict) and "total" in body:
        total = body["total"]
        if isinstance(total, bool) or not isinstance(total, int) or total < 0:
            raise RuntimeError(
                f"Invalid 'total' field in GET /api/campaigns/{campaign_id}/tracking-links "
                f"response: {total!r}, body={raw[:300]}"
            )
        return total

    if isinstance(body, list):
        return len(body)

    raise RuntimeError(
        f"Unexpected GET /api/campaigns/{campaign_id}/tracking-links response format "
        f"(expected JSON object with 'total' or JSON array): body={raw[:300]}"
    )


def verify_tracking_link_count(
    client: KeepAliveJsonClient,
    campaign_id: int,
    expected_count: int,
) -> int:
    try:
        status, body, raw = client.request_json(
            "GET",
            f"/api/campaigns/{campaign_id}/tracking-links",
            retry_on_disconnect=True,
        )
    except (http.client.HTTPException, OSError) as exc:
        raise RuntimeError(
            f"Network error during GET /api/campaigns/{campaign_id}/tracking-links: {exc}"
        ) from exc

    if status != 200:
        raise RuntimeError(
            f"Failed to verify tracking link count for campaign {campaign_id}: "
            f"HTTP {status}, body={raw[:300]}"
        )

    actual_count = extract_tracking_link_count(body, campaign_id, raw)
    if actual_count != expected_count:
        raise RuntimeError(
            f"Tracking link count mismatch for campaign {campaign_id}: "
            f"server has {actual_count}, expected {expected_count} short code(s)"
        )

    return actual_count


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Seed an ACTIVE campaign and ACTIVE tracking links for benchmarking."
    )
    parser.add_argument(
        "--base-url",
        default="http://127.0.0.1:8080",
        help="Target application base URL (default: http://127.0.0.1:8080)",
    )
    parser.add_argument(
        "--count",
        type=int,
        default=1000,
        help="Number of ACTIVE tracking links to create (default: 1000)",
    )
    parser.add_argument(
        "--output",
        default="short_codes.txt",
        help="Output file path for generated short codes, one per line (default: short_codes.txt)",
    )
    parser.add_argument(
        "--meta-output",
        default=None,
        help="Optional output JSON file path for seed metadata",
    )
    parser.add_argument(
        "--hot-meta-count",
        type=int,
        default=100,
        help="Number of leading tracking links to record in seed metadata hotLinks (default: 100, capped by --count)",
    )
    parser.add_argument(
        "--health-timeout",
        type=int,
        default=120,
        help="Max seconds to wait for /actuator/health UP (default: 120)",
    )
    parser.add_argument(
        "--target-url-prefix",
        default="https://example.com/bench/landing",
        help="Target URL prefix for generated tracking links",
    )
    args = parser.parse_args(argv)
    if args.count < 1:
        parser.error("--count must be >= 1")
    if args.hot_meta_count < 1:
        parser.error("--hot-meta-count must be >= 1")
    if args.health_timeout < 1:
        parser.error("--health-timeout must be >= 1")
    return args


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    started_at = time.monotonic()
    client = KeepAliveJsonClient(args.base_url)

    try:
        wait_for_health(client, args.health_timeout)
        campaign_id, campaign_name = create_active_campaign(client)
        short_codes, activated_via_patch, hot_links = seed_tracking_links(
            client,
            campaign_id=campaign_id,
            count=args.count,
            target_url_prefix=args.target_url_prefix,
            hot_meta_count=args.hot_meta_count,
        )
        verified_count = verify_tracking_link_count(
            client,
            campaign_id=campaign_id,
            expected_count=len(short_codes),
        )
    except (RuntimeError, http.client.HTTPException, OSError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    finally:
        client.close()

    output_path = pathlib.Path(args.output)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("w", encoding="utf-8", newline="\n") as fh:
        for code in short_codes:
            fh.write(f"{code}\n")

    elapsed = round(time.monotonic() - started_at, 3)
    metadata = {
        "campaign_id": campaign_id,
        "campaign_name": campaign_name,
        "requested_count": args.count,
        "created_count": len(short_codes),
        "verified_count": verified_count,
        "activated_via_patch_count": activated_via_patch,
        "channels": list(CHANNELS),
        "hot_meta_count": len(hot_links),
        "hotLinks": hot_links,
        "output": str(output_path),
        "elapsed_seconds": elapsed,
    }

    if args.meta_output:
        meta_path = pathlib.Path(args.meta_output)
        meta_path.parent.mkdir(parents=True, exist_ok=True)
        with meta_path.open("w", encoding="utf-8", newline="\n") as fh:
            json.dump(metadata, fh, indent=2)
            fh.write("\n")

    print(json.dumps(metadata, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())

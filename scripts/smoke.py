#!/usr/bin/env python3
"""Check Relay routes with short streaming requests and no fallback."""
import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        # Do not send a team credential or billable POST to a redirected endpoint.
        return None


def http_failure(error):
    # Even a remote gateway can send arbitrary HTML, JSON or sensitive identifiers.
    status = f"Relay returned HTTP {error.code}"
    try:
        message = json.loads(error.read(8192))["error"]["message"]
    except (OSError, KeyError, TypeError, ValueError, RecursionError):
        return status
    for category in ("insufficient_credits", "insufficient_quota", "rate_limit_exceeded",
                     "billing_error", "unsupported_parameter", "invalid_request"):
        if message == f"Provider returned {error.code} ({category})":
            return f"{status} ({category})"
    return status


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:3000")
    parser.add_argument("--model", required=True, action="append")
    parser.add_argument("--summary-only", action="store_true", help="Omit the response text")
    parser.add_argument("--max-tokens", type=int, choices=(48, 512), default=48,
                        help="Output limit for the synthetic request, including reasoning tokens")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--cache", action="store_true", help="Repeat and verify the cached response")
    mode.add_argument("--require-live", action="store_true",
                      help="Require live mode, no cache and provider-reported token counts")
    args = parser.parse_args()
    key = os.environ.get("RELAY_KEY")
    if not key:
        sys.exit("Set RELAY_KEY to a team key")
    address = urllib.parse.urlsplit(args.url)
    if (not address.hostname or address.username is not None or address.query or address.fragment
            or address.scheme not in ("http", "https")
            or (address.scheme == "http" and address.hostname not in ("127.0.0.1", "localhost", "::1"))):
        sys.exit("Use HTTPS for a remote gateway and omit credentials from the URL")

    base = args.url.rstrip("/") + "/v1/"
    opener = urllib.request.build_opener(NoRedirect)
    auth = {"Authorization": "Bearer " + key}
    if args.require_live:
        # Check the entire requested model list before the first potentially paid call.
        req = urllib.request.Request(base + "models", headers=auth)
        with opener.open(req, timeout=15) as response:
            if response.headers["X-Relay-Mode"] != "live":
                sys.exit("Expected a live gateway. No completions requested.")
            catalog = {m["id"]: m["owned_by"] for m in json.load(response)["data"]}
        for model in args.model:
            if model not in catalog:
                sys.exit(f"{model} is unavailable. No completions requested.")
            print(f"Configured route {model} via {catalog[model]}")

    def call(model):
        data = json.dumps({
            "model": model, "stream": True, "stream_options": {"include_usage": True},
            "messages": [{"role": "user", "content": "What is the capital of France? One word."}],
            "temperature": 0, "max_tokens": args.max_tokens,
        }).encode()
        req = urllib.request.Request(base + "chat/completions", data, {
            **auth, "Content-Type": "application/json", "X-Relay-Fallback": "false",
            "X-Relay-Cache": str(args.cache).lower(),
        })
        output = []
        usage = cost = None
        done = False
        with opener.open(req, timeout=90) as response:
            cache = response.headers["X-Relay-Cache"]
            mode = response.headers["X-Relay-Mode"]
            if response.headers["X-Relay-Model"] != model:
                sys.exit(f"{model} returned an unexpected route")
            if args.require_live and (mode != "live" or cache != "bypass"):
                sys.exit(f"{model} did not use a live, uncached route")
            for raw in response:
                line = raw.decode().strip()
                if line == "data: [DONE]":
                    done = True
                    break
                if line.startswith("data: "):
                    frame = json.loads(line[6:])
                    if "error" in frame:
                        sys.exit(f"{model} interrupted the stream")
                    if frame.get("model") != model:
                        sys.exit(f"{model} returned an unexpected frame model")
                    if frame.get("choices"):
                        delta = frame["choices"][0].get("delta", {}).get("content")
                        if delta:
                            output.append(delta)
                    if frame.get("usage"):
                        usage = int(frame["usage"]["total_tokens"])
                        cost = frame.get("relay", {}).get("cost_usd")
                        if args.require_live and frame.get("relay", {}).get("estimated") is not False:
                            sys.exit(f"{model} did not return provider-reported usage")
        if not done or not output or not usage:
            sys.exit(f"{model} is missing content, usage, or the terminal frame")
        summary = f"{model}  {mode}  {len(output)} deltas  {usage} tokens  cache={cache}"
        if cost is not None:
            summary += f"  catalog cost USD {float(cost):.9f}"
        if not args.summary_only:
            summary += f"  {''.join(output)[:120]!r}"
        print(summary)
        return cache, "".join(output)

    for name in args.model:
        state, first = call(name)
        if args.cache:
            if state == "bypass":
                sys.exit("Cache bypassed. Verify local embedding settings and provider usage.")
            state, second = call(name)
            if state != "hit" or first != second:
                sys.exit("Expected an identical cache hit")


if __name__ == "__main__":
    try:
        main()
    except urllib.error.HTTPError as error:
        sys.exit(http_failure(error))
    except (urllib.error.URLError, TimeoutError, KeyError, ValueError) as error:
        sys.exit(f"Relay verification failed: {error}")

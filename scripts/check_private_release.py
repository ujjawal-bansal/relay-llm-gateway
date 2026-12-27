#!/usr/bin/env python3
"""Acceptance checks for a fresh, isolated installation of the release ZIP."""
import argparse
import base64
import http.client
import json
import os
from pathlib import Path
import runpy
import time
import urllib.parse


def request(port, path, *, body=None, headers=None):
    # Loopback only. Never follow redirects when sending a session or setup key.
    connection = http.client.HTTPConnection("127.0.0.1", int(port), timeout=5)
    try:
        connection.request("POST" if body is not None else "GET", path, body=body,
                           headers=headers or {})
        response = connection.getresponse()
        if not 200 <= response.status < 300:
            raise RuntimeError(f"HTTP {response.status} from {path.split('?')[0]}")
        data = response.read()
        return (json.loads(data) if data else None), response.headers
    finally:
        connection.close()


def wait_for(check):
    deadline = time.monotonic() + 60
    while True:
        try:
            return check()
        except (OSError, http.client.HTTPException, RuntimeError):
            if time.monotonic() >= deadline:
                raise
            time.sleep(1)


def check_history(port, operator_key, previous):
    headers = {"Content-Type": "application/json", "X-Relay-Console": "1"}
    _, login = request(port, "/console/login", headers=headers,
                       body=json.dumps({"key": operator_key}))
    if not login.get("Set-Cookie"):
        raise RuntimeError("Expected an authenticated live console")
    headers["Cookie"] = login["Set-Cookie"].split(";", 1)[0]

    def inspect():
        rows, _ = request(port, "/console/logs", headers=headers)
        count = 6 if previous else 3
        if len(rows) != count:
            raise RuntimeError(f"Expected {count} isolated smoke logs, saw {len(rows)}")
        if any(row["status"] != 200 or row["model"] != "smollm2:135m-instruct-q4_K_M"
               or row["cost"] != 0 for row in rows):
            raise RuntimeError("Unexpected status, model or charge in smoke logs")
        ids = {row["id"] for row in rows}
        if len(ids) != count or not set(previous).issubset(ids):
            raise RuntimeError("Request IDs were duplicated or lost across restart")
        new = [row for row in rows if row["id"] not in previous]
        expected = ["bypass", "hit", "hit" if previous else "miss"]
        if sorted(row["cache"] for row in new) != expected:
            raise RuntimeError("Unexpected cache outcomes across restart")
        if any(row["estimated"] for row in new if row["cache"] == "bypass"):
            raise RuntimeError("Live Ollama usage missing")
        print(f"Verified {count} unique successful logs and cache outcomes {expected}")
        return sorted(ids)

    try:
        config, _ = request(port, "/console/config", headers=headers)
        if config["demo"] or config["role"] != "OPERATOR":
            raise RuntimeError("Expected operator access on a live gateway")
        return wait_for(inspect)
    finally:
        request(port, "/console/logout", headers=headers, body="{}")


def check_monitoring(prom, grafana, password):
    auth = base64.b64encode(("admin:" + password).encode()).decode()
    headers = {"Authorization": "Basic " + auth}

    def inspect():
        query = urllib.parse.urlencode({"query": 'up{job="relay"}'})
        data, _ = request(prom, "/api/v1/query?" + query)
        samples = data["data"]["result"]
        if len(samples) != 1 or samples[0]["value"][1] != "1":
            raise RuntimeError("Expected exactly one healthy Relay scrape target")
        source, _ = request(grafana, "/api/datasources/uid/relay-prom/health", headers=headers)
        view, _ = request(grafana, "/api/dashboards/uid/relay-overview", headers=headers)
        if source.get("status") != "OK" or len(view["dashboard"]["panels"]) != 10:
            raise RuntimeError("Grafana data source or dashboard unavailable")
        print("Verified the Prometheus scrape, Grafana data source and ten dashboard panels")

    wait_for(inspect)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--record", type=Path)
    mode.add_argument("--compare", type=Path)
    args = parser.parse_args()
    os.chdir(Path(__file__).resolve().parents[1])
    services = runpy.run_path("self-host")["private_config"]()

    def port(name):
        return services[name]["ports"][0]["published"]

    previous = json.loads(args.compare.read_text()) if args.compare else []
    if args.compare and len(set(previous)) != 3:
        raise RuntimeError("Expected three request IDs from the first startup")
    ids = check_history(port("gateway"), services["gateway"]["environment"]["RELAY_OPERATOR_KEY"],
                        previous)
    check_monitoring(port("prometheus"), port("grafana"),
                     services["grafana"]["environment"]["GF_SECURITY_ADMIN_PASSWORD"])
    if args.record:
        with args.record.open("x") as output:
            json.dump(ids, output)


if __name__ == "__main__":
    main()

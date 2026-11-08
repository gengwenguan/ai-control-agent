#!/usr/bin/env python3
"""Read-only TV on-demand capture checks and optional ADB CPU sampling."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import subprocess
import time
import urllib.request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--device", help="Authorized ADB serial for optional CPU sampling")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    base = args.base_url.rstrip("/") + "/api/v1/"

    def api(path):
        with opener.open(base + path, timeout=8) as response:
            return json.load(response)

    def image():
        started = time.monotonic()
        with opener.open(base + "screen/latest.jpg", timeout=8) as response:
            assert response.read().startswith(b"\xff\xd8")
            frame = json.loads(response.headers["X-Frame-Metadata"])
        return {"frame_id": int(frame["frameId"]), "latency_ms": round((time.monotonic() - started) * 1000, 1)}

    def cpu():
        if not args.device:
            return None
        script = """pid=$(cat /data/local/tmp/phone-control-shell.pid)
cat /proc/$pid/stat
cat /proc/stat
cat /proc/$pid/status
"""
        raw = subprocess.check_output([args.adb, "-s", args.device, "shell", script], text=True, timeout=10)
        process = re.search(r"^(\d+) \((.*)\) (.+)$", raw, re.M)
        fields = process[3].split()
        total = next(line for line in raw.splitlines() if line.startswith("cpu ")).split()[1:]
        return {"pid": int(process[1]), "ticks": int(fields[11]) + int(fields[12]),
                "total": sum(map(int, total[:8])), "cores": len(re.findall(r"^cpu\d+ ", raw, re.M)),
                "rss_kb": int(re.search(r"^VmRSS:\s+(\d+)", raw, re.M)[1])}

    initial = api("status")
    instance = initial["instanceId"]
    assert initial["controlBackend"] == "adb_shell" and initial["capture"]["mode"] == "on_demand"
    first = image()
    before = int(api("status")["capture"]["latestFrame"]["frameId"])
    first_cpu = cpu()
    started = time.monotonic()
    while time.monotonic() - started < 5:
        current = api("status")
        assert current["instanceId"] == instance and current["controlConnected"]
        assert current["capture"]["mode"] == "on_demand"
        assert int(current["capture"]["latestFrame"]["frameId"]) == before
        time.sleep(1)
    last_cpu = cpu()

    time.sleep(initial["capture"]["config"]["frameIntervalMs"] / 1000)
    with ThreadPoolExecutor(max_workers=4) as pool:
        requested = list(pool.map(lambda _: image(), range(4)))
    assert all(frame["frame_id"] > before and frame["latency_ms"] < 3500 for frame in requested), requested
    assert len({frame["frame_id"] for frame in requested}) == 1, requested

    result = {"ok": True, "instance": instance, "initial": first,
              "idle_seconds": round(time.monotonic() - started, 1),
              "idle_frame_id": before, "requested": requested}
    if first_cpu is not None:
        assert first_cpu["pid"] == last_cpu["pid"]
        delta = last_cpu["total"] - first_cpu["total"]
        usage = (last_cpu["ticks"] - first_cpu["ticks"]) * 100 / delta
        result.update(cpu_percent_one_core=round(usage * last_cpu["cores"], 2),
                      cpu_percent_total_machine=round(usage, 2),
                      rss_mib=round(last_cpu["rss_kb"] / 1024, 1))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2))
    print(json.dumps(result, ensure_ascii=False))
    print("PASS TV capture: no-request idle publishes no frame and concurrent requests coalesce")


if __name__ == "__main__":
    main()

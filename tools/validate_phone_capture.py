#!/usr/bin/env python3
"""Verify phone capture is request-driven and preserves its authorization; no input."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import time
import urllib.request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    base = args.base_url.rstrip("/") + "/api/v1/"

    def status():
        with opener.open(base + "status", timeout=8) as response:
            return json.load(response)

    def image():
        started = time.monotonic()
        with opener.open(base + "screen/latest.jpg", timeout=8) as response:
            data = response.read()
            assert data.startswith(b"\xff\xd8")
            frame = json.loads(response.headers["X-Frame-Metadata"])
        return {"frame_id": int(frame["frameId"]), "epoch": frame["screenEpoch"],
                "instance": frame["instanceId"], "bytes": len(data),
                "latency_ms": round((time.monotonic() - started) * 1000, 1)}

    first = status()
    assert first["deviceType"] == "phone" and first["deviceState"]["interactive"], "Use an awake test phone"
    assert first["capture"]["available"] and first["controlConnected"]
    assert first["capture"]["mode"] == "on_demand"
    instance = first["instanceId"]
    cycles = []
    initial = image()
    epoch = initial["epoch"]
    for cycle in range(2):
        current = status()
        old = int(current["capture"]["latestFrame"]["frameId"])
        time.sleep(1)
        unchanged = status()
        assert unchanged["capture"]["mode"] == "on_demand"
        assert int(unchanged["capture"]["latestFrame"]["frameId"]) == old
        with ThreadPoolExecutor(max_workers=4) as pool:
            fresh = list(pool.map(lambda _: image(), range(4)))
        assert all(frame["frame_id"] > old and frame["instance"] == instance and frame["epoch"] == epoch
                   and frame["latency_ms"] < 3500 for frame in fresh), fresh
        assert len({frame["frame_id"] for frame in fresh}) == 1, fresh
        after = status()
        assert after["capture"]["mode"] == "on_demand" and after["capture"]["available"]
        record = {"cycle": cycle + 1, "old_frame": old, "requested": fresh,
                  "source": after["capture"]["source"]}
        cycles.append(record)
        print(json.dumps(record, ensure_ascii=False), flush=True)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({"ok": True, "instance": instance, "epoch": epoch, "cycles": cycles},
                                      ensure_ascii=False, indent=2))
    print("PASS phone capture: no-request idle publishes no frame, concurrent requests coalesce, authorization preserved")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Exercise the real deployment CLI through a fake adb process, without devices."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
APK = "/data/local/tmp/phone-control-shell.apk"
FAKE_ADB = r'''#!/usr/bin/env python3
import hashlib, json, os, pathlib, sys
state_path = pathlib.Path(os.environ["TV_DEPLOY_STATE"])
state = json.loads(state_path.read_text())
args = sys.argv[3:]
state["calls"].append(args)
if args[0] == "push":
    state["temporary"] = pathlib.Path(args[1]).read_bytes().hex()
    if state.get("corrupt"):
        state["temporary"] = (bytes.fromhex(state["temporary"])[:-1] + b"!").hex()
    print("pushed")
elif args[0] == "pull":
    key = "temporary" if args[1].endswith(".upload") else "apk"
    pathlib.Path(args[2]).write_bytes(bytes.fromhex(state[key]))
    print("pulled")
elif args[0] == "install":
    print("Success")
elif args[0] == "shell":
    script = args[1]
    if "CONTROL_DATA_UNKNOWN" in script:
        print("CONTROL_DATA_READ_ONLY" if state.get("readonly") else "CONTROL_DATA_RW")
    elif "CONTROL_HASH_UNAVAILABLE" in script:
        key = "temporary" if ".apk.upload" in script else "apk"
        data = state.get(key)
        if data is None:
            print("CONTROL_APK_MISSING")
        elif state.get("nohash"):
            print("CONTROL_HASH_UNAVAILABLE")
            print(len(bytes.fromhex(data)))
        else:
            print(hashlib.sha256(bytes.fromhex(data)).hexdigest() + "  agent.apk")
    elif "CONTROL_STOPPED" in script:
        print("CONTROL_STOP_TIMEOUT" if state.get("stop_timeout") else "CONTROL_STOPPED")
    elif "CONTROL_APK_READY" in script:
        state["apk"] = state["temporary"]
        print("CONTROL_APK_READY")
    elif "CONTROL_STARTED" in script:
        print("CONTROL_STARTED")
    elif script == "cat":
        print("SHELL_AGENT_READY uid=2000 port=9080")
    elif script.startswith("am force-stop"):
        pass
    else:
        raise AssertionError(args)
else:
    raise AssertionError(args)
state_path.write_text(json.dumps(state))
'''


def main():
    with tempfile.TemporaryDirectory(prefix="tv-deploy-test-") as temporary:
        root = Path(temporary)
        fake = root / "adb"
        fake.write_text(FAKE_ADB)
        fake.chmod(0o700)
        apk = root / "agent.apk"
        data = b"PK\x03\x04" + b"new-apk" * 100
        apk.write_bytes(data)
        state_path = root / "state.json"
        env = {**os.environ, "TV_DEPLOY_STATE": str(state_path)}

        def run(**values):
            state_path.write_text(json.dumps({"calls": [], **values}))
            result = subprocess.run([sys.executable, str(ROOT / "tools/tv_shell.py"),
                                     "start", "--device", "mock:5555", "--adb", str(fake),
                                     "--apk", str(apk), "--install"],
                                    env=env, capture_output=True, text=True, timeout=15)
            return result, json.loads(state_path.read_text())

        result, state = run(apk=data.hex())
        assert result.returncode == 0, result.stderr
        assert not any(c[0] == "push" for c in state["calls"])
        assert "reusing" in result.stdout
        result, state = run(apk=b"old-apk".hex())
        assert result.returncode == 0, result.stderr
        calls = state["calls"]
        push = next(i for i, c in enumerate(calls) if c[0] == "push")
        verify = next(i for i, c in enumerate(calls) if c[0] == "shell" and
                      ".apk.upload" in c[1] and "CONTROL_HASH_UNAVAILABLE" in c[1])
        stop = next(i for i, c in enumerate(calls) if c[0] == "shell" and "CONTROL_STOPPED" in c[1])
        move = next(i for i, c in enumerate(calls) if c[0] == "shell" and "CONTROL_APK_READY" in c[1])
        start = next(i for i, c in enumerate(calls) if c[0] == "shell" and "CONTROL_STARTED" in c[1])
        assert push < verify < stop < move < start and calls[push][-1] == APK + ".upload"
        assert state["apk"] == data.hex()

        for fault in ("corrupt", "readonly", "stop_timeout"):
            result, state = run(apk=b"old-apk".hex(), **{fault: True})
            assert result.returncode != 0, (fault, result.stdout)
            assert state["apk"] == b"old-apk".hex()
            assert not any("CONTROL_STARTED" in c[-1] or "CONTROL_APK_READY" in c[-1]
                           for c in state["calls"])
            if fault in ("corrupt", "readonly"):
                assert not any("CONTROL_STOPPED" in c[-1] for c in state["calls"])
            if fault == "readonly":
                assert len(state["calls"]) == 1, state["calls"]
        result, state = run(apk=data.hex(), nohash=True)
        assert result.returncode == 0, result.stderr
        assert any(c[0] == "pull" for c in state["calls"])
        assert not any(c[0] == "push" for c in state["calls"])
    print("PASS CLI: unchanged APK reuse, verified staging before stop/rename/start, "
          "corrupt upload and stop timeout preserve APK, read-only preflight, hash fallback")


if __name__ == "__main__":
    main()

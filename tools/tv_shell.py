#!/usr/bin/env python3
"""Start the APK's standalone ADB shell backend on an authorized Android device."""
import argparse
import hashlib
import pathlib
import subprocess
import tempfile
import time

ROOT = pathlib.Path(__file__).resolve().parents[1]
STAGED_APK = "/data/local/tmp/phone-control-shell.apk"
PID_FILE = "/data/local/tmp/phone-control-shell.pid"
LOG_FILE = "/data/local/tmp/phone-control-shell.log"
ENTRY = "site.gwghome.aicontrol.shell.ShellAgent"
DATA_CHECK = """
while read device mountpoint filesystem options rest; do
    if [ "$mountpoint" = /data ]; then
        case ",$options," in
            *,ro,*) echo CONTROL_DATA_READ_ONLY; exit 1 ;;
            *,rw,*) echo CONTROL_DATA_RW; exit 0 ;;
        esac
    fi
done < /proc/mounts
echo CONTROL_DATA_UNKNOWN
exit 1
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("start", "stop", "status"))
    parser.add_argument("--device", required=True, help="ADB serial, e.g. 192.168.1.7:5555")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--apk", type=pathlib.Path, default=ROOT / "app/build/outputs/apk/debug/app-debug.apk")
    parser.add_argument("--quality", type=int, choices=range(20, 91), default=60, metavar="20..90")
    parser.add_argument("--interval", type=int, choices=(200, 300, 500, 800, 1000, 1500, 2000), default=200)
    parser.add_argument("--install", action="store_true", help="Also install/update the ordinary APK; may require on-TV confirmation")
    args = parser.parse_args()
    adb = [args.adb, "-s", args.device]

    def run(*command, script=None):
        # Legacy adbd does not forward stdin EOF reliably to `adb shell sh`.
        # Send a fixed script as the remote command instead.
        remote = ["shell", script] if script is not None else list(command)
        result = subprocess.run(adb + remote, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90)
        if result.returncode:
            raise RuntimeError(result.stdout.strip())
        return result.stdout.strip()

    def check_writable():
        output = run(script=DATA_CHECK)
        if output != "CONTROL_DATA_RW":
            raise RuntimeError(f"电视 /data 不可写，已停止部署；请检查或重启电视：{output}")

    def apk_matches(path, digest, size):
        output = run(script=f"""
if [ ! -f {path} ]; then echo CONTROL_APK_MISSING
elif command -v sha256sum >/dev/null 2>&1; then sha256sum {path}
else echo CONTROL_HASH_UNAVAILABLE; wc -c < {path}; fi
""")
        if output == "CONTROL_APK_MISSING":
            return False
        if output.startswith("CONTROL_HASH_UNAVAILABLE\n"):
            # Old builds without sha256sum: pull to the computer and hash there.
            if int(output.splitlines()[-1].strip()) != size:
                return False
            with tempfile.TemporaryDirectory(prefix="tv-apk-verify-") as temporary:
                local = pathlib.Path(temporary) / "agent.apk"
                run("pull", path, str(local))
                return local.stat().st_size == size and hashlib.sha256(local.read_bytes()).hexdigest() == digest
        hash_value = output.split()[0] if output else ""
        if len(hash_value) != 64 or any(c not in "0123456789abcdefABCDEF" for c in hash_value):
            raise RuntimeError(f"APK 校验值读取失败，旧 APK 与进程已保留：{output}")
        return hash_value.lower() == digest

    # Only terminate our verified entry point, never an arbitrary reused PID.
    stop = f"""
if [ -f {PID_FILE} ]; then
    pid=$(cat {PID_FILE})
    case "$pid" in ''|*[!0-9]*) exit 1 ;; esac
    if [ -r /proc/$pid/cmdline ]; then
        name=$(tr '\\000' ' ' < /proc/$pid/cmdline)
        case "$name" in
            *{ENTRY}*)
                kill "$pid" || exit 1
                attempts=0
                while kill -0 "$pid" 2>/dev/null; do
                    name=$(tr '\\000' ' ' < /proc/$pid/cmdline 2>/dev/null)
                    case "$name" in *{ENTRY}*) ;; *) break ;; esac
                    if [ "$attempts" -ge 5 ]; then echo CONTROL_STOP_TIMEOUT; exit 1; fi
                    sleep 1
                    attempts=$((attempts + 1))
                done ;;
            *) echo "Ignoring stale ShellAgent PID; other process left running" ;;
        esac
    fi
    rm -f {PID_FILE} || exit 1
fi
echo CONTROL_STOPPED
"""
    if args.action == "stop":
        output = run(script=stop)
        if "CONTROL_STOPPED" not in output:
            raise RuntimeError(f"停止旧进程失败：{output}")
        print("Shell agent stopped.")
        return
    if args.action == "status":
        print(run("shell", "sh", script=f"""
if [ -f {PID_FILE} ]; then
    pid=$(cat {PID_FILE})
    if kill -0 "$pid" 2>/dev/null; then
        tr '\\000' ' ' < /proc/$pid/cmdline
        echo
        tail -n 5 {LOG_FILE}
    else echo "Shell agent is not running"; fi
else echo "Shell agent has not been started"; fi
"""))
        return
    if not args.apk.is_file():
        parser.error(f"APK missing: {args.apk}; run ./gradlew :app:assembleDebug first")
    data = args.apk.read_bytes()
    if not 4 <= len(data) <= 16 * 1024 * 1024 or not data.startswith(b"PK\x03\x04"):
        parser.error("APK must be a ZIP archive no larger than 16 MiB")
    check_writable()
    digest = hashlib.sha256(data).hexdigest()
    replace_apk = not apk_matches(STAGED_APK, digest, len(data))
    if replace_apk:
        print(run("push", str(args.apk.resolve()), STAGED_APK + ".upload"))
        if not apk_matches(STAGED_APK + ".upload", digest, len(data)):
            raise RuntimeError("临时 APK 校验失败，旧 APK 与进程已保留")
    else:
        print("APK unchanged; reusing the existing file.")
    check_writable()
    if args.install:
        print(run("install", "--no-streaming", "-r", str(args.apk.resolve())))
    output = run(script=stop)
    if "CONTROL_STOPPED" not in output:
        raise RuntimeError(f"停止旧进程失败，旧 APK 已保留：{output}")
    if replace_apk:
        output = run(script=f"mv {STAGED_APK}.upload {STAGED_APK} && echo CONTROL_APK_READY")
        if output != "CONTROL_APK_READY":
            raise RuntimeError(f"替换 APK 失败：{output}")
    # Release port 9080 if the optional ordinary App is present.
    run(script="am force-stop site.gwghome.aicontrol >/dev/null 2>&1 || true")
    output = run(script=f"""
trap '' HUP
CLASSPATH={STAGED_APK} app_process /system/bin {ENTRY} {args.quality} {args.interval} > {LOG_FILE} 2>&1 < /dev/null &
echo $! > {PID_FILE} || exit 1
echo CONTROL_STARTED
""")
    if "CONTROL_STARTED" not in output:
        raise RuntimeError(f"启动失败：{output}")
    for _ in range(30):
        log = run("shell", "cat", LOG_FILE)
        if "SHELL_AGENT_READY" in log:
            print(log)
            print("Ready. Open http://<device-ip>:9080/ ; the computer may now disconnect.")
            return
        if "Exception" in log or "Error" in log:
            raise RuntimeError(log)
        time.sleep(0.3)
    raise RuntimeError(f"Startup did not finish; read {LOG_FILE} on the device.\n{log}")


if __name__ == "__main__":
    main()

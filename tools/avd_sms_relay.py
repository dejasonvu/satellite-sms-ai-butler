#!/usr/bin/env python3
"""Local SMS center for the two course AVDs (store-and-forward).

Polls each app's outbox (files/device.json) over adb and injects every SUBMITTED
frame into the other emulator's modem with `adb emu sms send`.

- A frame counts as delivered only after the emulator console answers OK.
  On failure it stays queued and is retried with backoff (1, 2, 4 ... 30 s).
- Frames leave each phone in order: a failing frame holds back later frames
  from the same phone, like an SMSC queue for one recipient.
- A phone that cannot be read (torn file, adb timeout, wrong pairing) only
  pauses its own direction; the other direction keeps working.
- Delivered frames are recorded in a state file, so a restart neither drops
  frames submitted while the relay was down nor delivers a frame twice.
"""

import argparse
import hashlib
import json
import os
import subprocess
import time
from pathlib import Path


CLIENT = "emulator-5554", "pcs.sms.app.client", "15555215554"
GATEWAY = "emulator-5556", "pcs.sms.app.gateway", "15555215556"
DIRECTIONS = [(CLIENT, GATEWAY), (GATEWAY, CLIENT)]
DEFAULT_STATE = Path(__file__).resolve().parent.parent / "build" / "avd_sms_relay_state.json"
MAX_BACKOFF_SECONDS = 30.0


class Unavailable(Exception):
    """A transient problem; the relay retries on a later poll."""


def adb_runner(executable):
    def run(serial, *arguments):
        return subprocess.run(
            [executable, "-s", serial, *arguments],
            capture_output=True,
            check=True,
            timeout=10,
            text=True,
            encoding="utf-8",
        ).stdout
    return run


def frame_key(source, row):
    # attempt and startedAtMs change when the app resends with the same ID,
    # so a manual resend is forwarded again while a poll never is.
    raw = f"{source[0]}|{row['wire']}|{row.get('attempt', 0)}|{row.get('startedAtMs', 0)}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def label(row):
    frame = row.get("frame", {})
    return f"{frame.get('type', '?')} {frame.get('id', '????')}"


class Relay:
    def __init__(self, adb, state_path, log=print, clock=time.monotonic):
        self.adb = adb
        self.state_path = Path(state_path)
        self.log = log
        self.clock = clock
        self.delivered = set()
        self.retry = {}    # frame key -> (failures, earliest next attempt)
        self.paused = {}   # direction name -> reason, so each pause is logged once
        if self.state_path.exists():
            self.delivered = set(json.loads(self.state_path.read_text(encoding="utf-8"))["delivered"])
        else:
            # First run: do not replay frames the phones sent before the relay existed.
            skipped = 0
            for source, destination in DIRECTIONS:
                try:
                    rows = self.outbox(source, destination)
                except Unavailable:
                    continue
                for row in rows:
                    self.delivered.add(frame_key(source, row))
                    skipped += 1
            self.save()
            self.log(f"首次啟動：略過 {skipped} 筆啟動前已送出的封包。")

    def outbox(self, source, destination):
        serial, package, _ = source
        try:
            raw = self.adb(serial, "exec-out", "run-as", package, "cat", "files/device.json")
            state = json.loads(raw)
        except (OSError, subprocess.SubprocessError, ValueError) as error:
            raise Unavailable(f"讀不到 {serial} 的送件匣（{type(error).__name__}）") from None
        port = destination[0].removeprefix("emulator-")
        if state.get("destination", port) not in (port, destination[2], "+" + destination[2]):
            raise Unavailable(f"{serial} 的配對對象不是 {destination[0]}")
        return [row for row in state.get("sends", []) if row.get("status") == "SUBMITTED"]

    def deliver(self, source, destination, wire):
        # The emulator console encodes and splits long SMS messages for the modem.
        escaped = wire.replace("\\", "\\\\")
        try:
            response = self.adb(destination[0], "emu", "sms", "send", source[2], escaped)
        except (OSError, subprocess.SubprocessError) as error:
            raise Unavailable(type(error).__name__) from None
        if "OK" not in response.splitlines():
            raise Unavailable("模擬器 console 拒絕")

    def step(self):
        for source, destination in DIRECTIONS:
            name = f"{source[0]} → {destination[0]}"
            try:
                rows = self.outbox(source, destination)
            except Unavailable as error:
                if self.paused.get(name) != str(error):
                    self.log(f"{name} 暫停：{error}。另一個方向照常運作，稍後自動重試。")
                    self.paused[name] = str(error)
                continue
            if self.paused.pop(name, None) is not None:
                self.log(f"{name} 恢復")
            for row in rows:
                key = frame_key(source, row)
                if key in self.delivered:
                    continue
                failures, not_before = self.retry.get(key, (0, 0.0))
                if self.clock() < not_before:
                    break
                try:
                    self.deliver(source, destination, row["wire"])
                except Unavailable as error:
                    failures += 1
                    delay = min(MAX_BACKOFF_SECONDS, 2.0 ** (failures - 1))
                    self.retry[key] = (failures, self.clock() + delay)
                    self.log(f"{label(row)} 交給 {destination[0]} 失敗（第 {failures} 次：{error}），"
                             f"{delay:g} 秒後重試")
                    break
                self.retry.pop(key, None)
                self.delivered.add(key)
                self.save()
                note = f"（重試 {failures} 次後成功）" if failures else ""
                self.log(f"{label(row)} 已交給 {destination[0]} 的虛擬數據機{note}")

    def save(self):
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        temporary = self.state_path.with_suffix(".tmp")
        temporary.write_text(json.dumps({"delivered": sorted(self.delivered)}), encoding="utf-8")
        os.replace(temporary, self.state_path)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--adb", default="adb", help="path to Android platform-tools adb")
    parser.add_argument("--state", type=Path, default=DEFAULT_STATE, help="delivery record (default: %(default)s)")
    parser.add_argument("--fresh", action="store_true",
                        help="forget the delivery record and skip frames the phones already sent")
    args = parser.parse_args()
    if args.fresh:
        args.state.unlink(missing_ok=True)
    relay = Relay(adb_runner(args.adb), args.state, log=lambda message: print(message, flush=True))
    print("Local SMS relay ready for emulator-5554 ↔ emulator-5556. Press Ctrl+C to stop.", flush=True)
    try:
        while True:
            relay.step()
            time.sleep(0.5)
    except KeyboardInterrupt:
        return


if __name__ == "__main__":
    main()

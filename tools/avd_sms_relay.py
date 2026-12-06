#!/usr/bin/env python3
"""Forward submitted SMS between the two course AVDs using their modem consoles."""

import argparse
import json
import subprocess
import time


CLIENT = "emulator-5554", "pcs.sms.app.client", "15555215554"
GATEWAY = "emulator-5556", "pcs.sms.app.gateway", "15555215556"


def adb(executable, serial, *arguments):
    return subprocess.run(
        [executable, "-s", serial, *arguments],
        capture_output=True,
        check=True,
        timeout=10,
        text=True,
        encoding="utf-8",
    ).stdout


def submitted(executable, endpoint, destination):
    serial, package, _ = endpoint
    raw = adb(executable, serial, "exec-out", "run-as", package, "cat", "files/device.json")
    state = json.loads(raw)
    port = destination[0].removeprefix("emulator-")
    if state.get("destination", port) not in (port, destination[2], "+" + destination[2]):
        raise ValueError(f"{serial} is not paired with {destination[0]}")
    return [row for row in state.get("sends", []) if row.get("status") == "SUBMITTED"]


def deliver(executable, source, destination, wire):
    # The emulator console encodes and splits long SMS messages for the modem.
    escaped = wire.replace("\\", "\\\\")
    response = adb(executable, destination[0], "emu", "sms", "send", source[2], escaped)
    if "OK" not in response.splitlines():
        raise RuntimeError("Emulator console rejected the SMS")


def run(executable):
    directions = [(CLIENT, GATEWAY), (GATEWAY, CLIENT)]
    seen = {}
    for source, destination in directions:
        seen[source[0]] = {row["wire"] for row in submitted(executable, source, destination)}
    print("Local SMS relay ready for emulator-5554 ↔ emulator-5556. Press Ctrl+C to stop.", flush=True)
    while True:
        for source, destination in directions:
            for row in submitted(executable, source, destination):
                wire = row["wire"]
                if wire in seen[source[0]]:
                    continue
                frame = row["frame"]
                deliver(executable, source, destination, wire)
                seen[source[0]].add(wire)
                print(f"{frame['type']} {frame['id']} 已交給 {destination[0]} 的虛擬數據機", flush=True)
        time.sleep(0.5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb", help="path to Android platform-tools adb")
    args = parser.parse_args()
    try:
        run(args.adb)
    except KeyboardInterrupt:
        return
    except (OSError, subprocess.SubprocessError, ValueError, RuntimeError) as error:
        # Failure output may contain a wire packet or private debug state.
        raise SystemExit(
            f"{type(error).__name__}: check both AVD connections, pairings and SMS console. "
            "Restart the relay before sending another demo message."
        ) from None


if __name__ == "__main__":
    main()

"""Failure-recovery tests for the local SMS center.

Run: python3 -m unittest discover -s tools -p 'test_*.py'
"""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from avd_sms_relay import Relay  # noqa: E402

CLIENT, GATEWAY = "emulator-5554", "emulator-5556"


def row(frame_id, kind="U", attempt=1, started=1000, status="SUBMITTED"):
    return {"frame": {"type": kind, "id": frame_id}, "wire": f"BEGIN {kind} {frame_id} - tag body END",
            "status": status, "attempt": attempt, "startedAtMs": started}


class FakeAdb:
    """Two fake emulators: outbox reads and console SMS injection."""

    def __init__(self):
        self.outboxes = {CLIENT: [], GATEWAY: []}
        self.torn_reads = {}       # serial -> number of empty (half-written) reads
        self.unreachable = set()   # serials whose adb calls time out
        self.rejects = {}          # destination serial -> number of console rejections
        self.delivered = []        # (destination serial, frame id) in arrival order

    def __call__(self, serial, *arguments):
        if serial in self.unreachable:
            raise subprocess.TimeoutExpired("adb", 10)
        if arguments[0] == "exec-out":
            if self.torn_reads.get(serial, 0):
                self.torn_reads[serial] -= 1
                return ""
            return json.dumps({"sends": self.outboxes[serial]})
        assert arguments[:3] == ("emu", "sms", "send")
        if self.rejects.get(serial, 0):
            self.rejects[serial] -= 1
            return "KO: modem busy\n"
        self.delivered.append((serial, arguments[4].split()[2]))
        return "OK\n"


class RelayRecoveryTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.state = Path(self.directory.name) / "state.json"
        self.adb = FakeAdb()
        self.now = 0.0
        self.logs = []

    def tearDown(self):
        self.directory.cleanup()

    def relay(self):
        return Relay(self.adb, self.state, log=self.logs.append, clock=lambda: self.now)

    def test_single_failure_is_retried_until_delivered(self):
        relay = self.relay()
        self.adb.outboxes[GATEWAY].append(row("0001"))
        self.adb.rejects[CLIENT] = 1
        relay.step()
        self.assertEqual(self.adb.delivered, [])
        relay.step()                      # still inside the 1 s backoff
        self.assertEqual(self.adb.delivered, [])
        self.now = 1.0
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001")])
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001")])

    def test_failed_frame_holds_back_later_frames_from_same_phone(self):
        relay = self.relay()
        self.adb.outboxes[GATEWAY] += [row("0001"), row("0002")]
        self.adb.rejects[CLIENT] = 2
        relay.step()
        self.now = 1.0
        relay.step()
        self.assertEqual(self.adb.delivered, [])
        self.now = 3.0
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001"), (CLIENT, "0002")])

    def test_torn_outbox_read_does_not_stop_the_relay(self):
        relay = self.relay()
        self.adb.outboxes[CLIENT].append(row("0001", kind="R"))
        self.adb.torn_reads[CLIENT] = 1
        relay.step()
        relay.step()
        self.assertEqual(self.adb.delivered, [(GATEWAY, "0001")])

    def test_one_direction_blocked_while_other_works(self):
        relay = self.relay()
        self.adb.outboxes[CLIENT].append(row("0001", kind="R"))
        self.adb.outboxes[GATEWAY].append(row("0002"))
        self.adb.rejects[CLIENT] = 99                 # Client cannot receive ...
        relay.step()
        self.assertEqual(self.adb.delivered, [(GATEWAY, "0001")])  # ... but its reply still goes out
        self.adb.rejects[CLIENT] = 0
        self.now = 60.0
        relay.step()
        self.assertEqual(self.adb.delivered, [(GATEWAY, "0001"), (CLIENT, "0002")])

    def test_unreachable_phone_recovers(self):
        relay = self.relay()
        self.adb.unreachable.add(CLIENT)
        self.adb.outboxes[GATEWAY].append(row("0001"))
        relay.step()
        self.assertEqual(self.adb.delivered, [])
        self.adb.unreachable.clear()
        self.now = 60.0
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001")])
        self.assertTrue(any("恢復" in line for line in self.logs))

    def test_reading_one_phone_fails_but_other_direction_delivers(self):
        relay = self.relay()
        self.adb.outboxes[CLIENT].append(row("0001", kind="R"))
        self.adb.outboxes[GATEWAY].append(row("0002"))
        self.adb.torn_reads[CLIENT] = 5
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0002")])
        self.assertEqual(sum("暫停" in line for line in self.logs), 1)

    def test_restart_neither_drops_nor_repeats(self):
        relay = self.relay()
        self.adb.outboxes[GATEWAY].append(row("0001"))
        relay.step()
        del relay                                     # relay goes down ...
        self.adb.outboxes[CLIENT].append(row("0001", kind="R"))  # ... while the Client replies
        restarted = self.relay()
        restarted.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001"), (GATEWAY, "0001")])

    def test_manual_resend_with_same_id_is_forwarded_again(self):
        relay = self.relay()
        self.adb.outboxes[GATEWAY].append(row("0001"))
        relay.step()
        self.adb.outboxes[GATEWAY][0].update(attempt=2, startedAtMs=2000)
        relay.step()
        self.assertEqual(self.adb.delivered, [(CLIENT, "0001"), (CLIENT, "0001")])

    def test_first_run_skips_frames_sent_before_relay_existed(self):
        self.adb.outboxes[GATEWAY].append(row("0001"))
        relay = self.relay()
        relay.step()
        self.assertEqual(self.adb.delivered, [])

    def test_only_submitted_frames_are_forwarded(self):
        relay = self.relay()
        self.adb.outboxes[GATEWAY] += [row("0001", status="SENDING"), row("0002", status="FAILED")]
        relay.step()
        self.assertEqual(self.adb.delivered, [])


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Require the Dart H2 integration test to execute and pass."""

import json
import sys


def verify(path):
    with open(path, encoding="utf-8") as report:
        events = [json.loads(line) for line in report if line.strip()]
    started = {
        event["test"]["id"]
        for event in events
        if event.get("type") == "testStart" and "H2 supports Dart L1" in event.get("test", {}).get("name", "")
    }
    completed = {event.get("testID"): event for event in events if event.get("type") == "testDone"}
    if len(started) != 1:
        raise ValueError("Dart H2 L1 integration test did not start exactly once")
    result = completed.get(next(iter(started)))
    if result is None or result.get("result") != "success" or result.get("skipped"):
        raise ValueError(f"Dart H2 L1 integration test did not pass: {result}")
    if not any(event.get("type") == "done" and event.get("success") for event in events):
        raise ValueError("Dart test runner did not report successful completion")


if __name__ == "__main__":
    verify(sys.argv[1])

#!/usr/bin/env python3
"""Require exactly one executed and passing .NET release-gate test."""

import sys
import xml.etree.ElementTree as ET


def verify(path):
    root = ET.parse(path).getroot()
    counters = root.find(".//{*}ResultSummary/{*}Counters")
    expected = {"total": "1", "executed": "1", "passed": "1", "failed": "0", "notExecuted": "0"}
    if counters is None or any(counters.get(key) != value for key, value in expected.items()):
        raise ValueError(f".NET H2 L1 integration test did not execute and pass: "
                         f"{counters.attrib if counters is not None else 'no counters'}")


if __name__ == "__main__":
    verify(sys.argv[1])

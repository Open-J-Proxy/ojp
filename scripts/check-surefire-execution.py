#!/usr/bin/env python3
"""Require a selected Surefire suite to execute at least one test successfully."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def require_execution(reports, suite):
    matches = sorted(reports.glob(f"TEST-*.{suite}.xml"))
    if len(matches) != 1:
        raise ValueError(f"{suite}: expected one fresh Surefire XML report, found {len(matches)}")
    result = ET.parse(matches[0]).getroot()
    tests, skipped, failures, errors = (
        int(result.attrib[key]) for key in ("tests", "skipped", "failures", "errors")
    )
    if failures or errors or tests <= skipped:
        raise ValueError(f"{suite}: tests={tests}, skipped={skipped}, failures={failures}, errors={errors}")
    print(f"{suite}: {tests - skipped} tests executed, {skipped} skipped")


if __name__ == "__main__":
    try:
        require_execution(Path(sys.argv[1]), sys.argv[2])
    except (ValueError, KeyError, ET.ParseError) as error:
        sys.exit(str(error))

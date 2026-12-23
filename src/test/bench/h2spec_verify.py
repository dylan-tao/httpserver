#!/usr/bin/env python3
"""Verify an h2spec JUnit report for the dual-stack BenchServer.

The server speaks HTTP/1.1 and h2c on one port. h2spec's 3.5/2 ("Sends invalid
connection preface") assumes a pure h2 endpoint and sends a non-HTTP/2 line
that a dual-stack server correctly answers with an HTTP/1.1 400; the h2spec
parser then reads that response as a broken HTTP/2 frame and reports
"unexpected EOF". That single case is allowed to fail. Every other h2spec
test must pass, and the report must contain the full suite so a typo in the
path or selector cannot silently pass by running zero tests.
"""

import argparse
import sys
import xml.etree.ElementTree as ET

ALLOWED_PACKAGE = "http2/3.5"
ALLOWED_NAME = "Sends invalid connection preface"
EXPECTED_TESTS = 146


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", help="h2spec JUnit XML report")
    parser.add_argument("--expected-tests", type=int, default=EXPECTED_TESTS)
    parser.add_argument("--log", default="", help="optional h2spec console log to print on failure")
    args = parser.parse_args()

    try:
        root = ET.parse(args.report).getroot()
    except (OSError, ET.ParseError) as exc:
        print(f"ERROR: cannot parse h2spec report {args.report}: {exc}", file=sys.stderr)
        return 2

    total = 0
    failed = []
    allowed_failed = 0
    for suite in root.iter("testsuite"):
        for case in suite.findall("testcase"):
            total += 1
            problems = list(case.findall("failure")) + list(case.findall("error"))
            if not problems:
                continue
            package = case.attrib.get("package", suite.attrib.get("package", ""))
            name = case.attrib.get("classname", "")
            if package == ALLOWED_PACKAGE and name == ALLOWED_NAME:
                allowed_failed += 1
            else:
                message = (problems[0].text or "").strip().splitlines()
                detail = message[-1] if message else "failed"
                failed.append(f"{package}: {name} ({detail})")

    if total < args.expected_tests:
        print(f"ERROR: h2spec ran only {total} tests, expected at least {args.expected_tests}", file=sys.stderr)
        return 1
    if failed:
        print(f"h2spec FAILED: {len(failed)} unexpected failure(s) out of {total} tests (allowed dual-stack case failed: {allowed_failed})",
              file=sys.stderr)
        for item in failed:
            print(f"  - {item}", file=sys.stderr)
        if args.log:
            try:
                with open(args.log, encoding="utf-8") as fh:
                    print("--- h2spec log ---", file=sys.stderr)
                    print(fh.read(), file=sys.stderr)
            except OSError:
                pass
        return 1
    print(f"h2spec OK: {total} tests, {total - allowed_failed} passed, "
          f"{allowed_failed} allowed dual-stack failure (3.5/2 invalid preface)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Turns the failures in a unittest log into GitHub Actions annotations.

Job logs need admin rights to read through GitHub's API; annotations do not,
so a failure can be looked into from anywhere. Usage (in a workflow step
that runs if the tests failed):

    python3 tests/annotate_failures.py guest.log

Prints one ::error:: command per failed or broken test, each with the
test's traceback (shortened to fit an annotation), or, when the log holds
no unittest report (the run died early), the log's last lines.
"""

import re
import sys

LIMIT = 4000  # characters per annotation; GitHub cuts longer ones anyway
SEPARATOR = "=" * 70


def escape(text):
    """Escapes text for a workflow command's message."""
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def failures(log):
    """Yields (title, body) per FAIL or ERROR block of a unittest report."""
    report = log.split("\n" + SEPARATOR + "\n")
    for block in report[1:]:
        lines = block.split("\n")
        title = lines[0].strip()
        if not re.match(r"^(FAIL|ERROR): ", title):
            continue
        body = "\n".join(lines[1:])
        # The report ends with a line of dashes, "Ran N tests" and the result.
        body = body.split("\n" + "-" * 70 + "\nRan ", 1)[0].strip("-\n")
        yield title, body


def main(path):
    with open(path, errors="replace") as f:
        log = f.read()
    found = False
    for title, body in failures(log):
        found = True
        if len(body) > LIMIT:
            body = "...\n" + body[-LIMIT:]
        print("::error title=%s::%s" % (escape(title).replace(",", "%2C").replace(":", "%3A"), escape(body)))
    if not found:
        tail = "\n".join(log.rstrip("\n").split("\n")[-40:])
        print("::error title=Tests failed (no unittest report)::%s" % escape(tail[-LIMIT:]))


if __name__ == "__main__":
    main(sys.argv[1])

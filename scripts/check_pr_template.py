#!/usr/bin/env python3
"""Fails a pull request whose body does not follow .github/pull_request_template.md.

The template file is the source of truth: every heading it declares must appear in the
body and every checkbox it declares must be checked or carry a justified N/A. The
exceptions are the boxes that can only be true at merge time (review, Copilot threads,
CI) and the sections whose boxes are alternatives rather than requirements (Type of
Change, Reproduction), where one checked entry is enough.

Run with --selftest to exercise the validator itself.
"""

import os
import re
import sys
from pathlib import Path

TEMPLATE_PATH = Path(".github/pull_request_template.md")
MERGE_TIME_MARKERS = (
    "Multi-skill review",
    "copilot-pull-request-reviewer",
    "CI check-runs green",
)
ALTERNATIVE_SECTIONS = ("## Type of Change", "## Reproduction")
JUSTIFIED_NA = re.compile(r"N/A\s*[-:]\s*\S", re.IGNORECASE)
CHECKBOX = re.compile(r"^- \[([ xX])\] (.*)$")
CHECKED = re.compile(r"^\s*- \[[xX]\]")
MIN_SUMMARY_CHARS = 40
# the label prefix that identifies a template checkbox in the body
KEY_CHARS = 40
VALIDATION_STATEMENT = (
    "> **Validation Statement:** `validated on palakpsheth/lissen-android-smart, Zulu JDK 25, "
    "cmd: bash scripts/pr_check.sh (7/7 PASS)`"
)


def headings(text: str) -> list[str]:
    return [line.strip() for line in text.splitlines() if line.startswith("## ")]


def section(
    body: str,
    heading: str,
) -> str | None:
    start = body.find(heading)
    if start < 0:
        return None
    start += len(heading)
    following = re.search(r"^## ", body[start:], re.MULTILINE)
    return body[start : start + following.start()] if following else body[start:]


def without_comments(text: str) -> str:
    return re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)


def template_checkboxes(template: str) -> list[tuple[str, str]]:
    """Every checkbox of the template paired with the section it belongs to."""
    boxes: list[tuple[str, str]] = []
    current = ""
    for line in template.splitlines():
        if line.startswith("## "):
            current = line.strip()
        match = CHECKBOX.match(line.strip())
        if match:
            boxes.append((current, match.group(2)))
    return boxes


def validate(
    body: str,
    template: str,
) -> list[str]:
    errors: list[str] = []
    if not body.strip():
        return ["the pull request body is empty"]
    # a heading inside an HTML comment is not a section
    body = without_comments(body)

    for heading in headings(template):
        if heading not in body:
            errors.append(f"missing section {heading!r}")

    summary = (section(body, "## Summary of Changes") or "").strip()
    if len(summary) < MIN_SUMMARY_CHARS:
        errors.append(
            f"Summary of Changes is missing or too short ({MIN_SUMMARY_CHARS}+ characters): "
            "describe the change and its motivation",
        )

    receipt = section(body, "## Validation Receipt") or ""
    statement = re.search(
        r"^> \*\*Validation Statement:\*\*(.*)$", receipt, re.MULTILINE
    )
    if statement is None:
        errors.append("Validation Receipt needs a `> **Validation Statement:**` line")
    else:
        line = statement.group(1)
        has_statement = (
            "validated on palakpsheth/lissen-android-smart" in line
            and "pr_check.sh (7/7 PASS)" in line
        )
        if not has_statement and not JUSTIFIED_NA.search(line):
            errors.append(
                "Validation Statement needs `validated on palakpsheth/lissen-android-smart ... "
                "bash scripts/pr_check.sh (7/7 PASS)` or `N/A - <justification>` on the same line",
            )

    body_lines = body.splitlines()
    boxes: dict[str, list[str]] = {}
    for section_name, label in template_checkboxes(template):
        boxes.setdefault(section_name, []).append(label)

    for section_name, labels in boxes.items():
        if any(section_name.startswith(name) for name in ALTERNATIVE_SECTIONS):
            if not any(
                CHECKED.match(line)
                for label in labels
                for line in body_lines
                if label[:KEY_CHARS] in line
            ):
                errors.append(f"{section_name}: check at least one option")
            continue
        for label in labels:
            if any(marker in label for marker in MERGE_TIME_MARKERS):
                continue
            candidates = [line for line in body_lines if label[:KEY_CHARS] in line]
            if not candidates:
                errors.append(f"{section_name}: missing checkbox {label[:70]!r}")
            elif not any(
                CHECKED.match(line) or JUSTIFIED_NA.search(line) for line in candidates
            ):
                errors.append(
                    f"{section_name}: unchecked and no justified N/A on the line "
                    f"(write `N/A - <justification>`) {label[:70]!r}",
                )

    screenshots = section(body, "## Screenshots")
    if "## Screenshots" in template and screenshots is not None:
        if (
            "![" not in screenshots
            and "http" not in screenshots
            and not JUSTIFIED_NA.search(screenshots)
        ):
            errors.append(
                "Screenshots: attach or link the images, or write `N/A - <justification>`"
            )

    return errors


def filled_template(template: str) -> str:
    """A body that satisfies every rule, used as the selftest baseline."""
    lines: list[str] = []
    for line in template.splitlines():
        stripped = line.strip()
        if stripped.startswith("## "):
            lines.append(stripped)
            if stripped.startswith("## Summary"):
                lines.append(
                    "A summary that is long enough for the minimum length check."
                )
            elif stripped.startswith("## Validation Receipt"):
                lines.append(VALIDATION_STATEMENT)
            elif stripped.startswith("## Screenshots"):
                lines.append("N/A - selftest")
            continue
        match = CHECKBOX.match(stripped)
        if match:
            lines.append(f"- [x] {match.group(2)}")
    return "\n".join(lines)


def selftest(template: str) -> int:
    base = filled_template(template)
    lines = base.splitlines()
    stage = next(line for line in lines if "**Stage 1" in line)
    merge_box = next(line for line in lines if "Multi-skill review" in line)
    reproduction = next(
        line for line in lines if line.startswith("- [x] Failing reproduction")
    )
    cases = [
        ("filled template passes", base, True),
        (
            "capital X is checked",
            base.replace(stage, stage.replace("[x]", "[X]")),
            True,
        ),
        ("indented box is checked", base.replace(stage, f"  {stage}"), True),
        (
            "unchecked stage without N/A fails",
            base.replace(stage, stage.replace("[x]", "[ ]")),
            False,
        ),
        (
            "bare N/A stage fails",
            base.replace(stage, f"{stage.replace('[x]', '[ ]')} N/A"),
            False,
        ),
        (
            "justified N/A stage passes",
            base.replace(stage, f"{stage.replace('[x]', '[ ]')} N/A - docs-only"),
            True,
        ),
        (
            "unchecked merge-time box passes",
            base.replace(merge_box, merge_box.replace("[x]", "[ ]")),
            True,
        ),
        (
            "one alternative option is enough",
            base.replace(reproduction, reproduction.replace("[x]", "[ ]")),
            True,
        ),
        (
            "missing section fails",
            base.replace("## Upstream Fit", "## Upstream Thing"),
            False,
        ),
        (
            "commented-out section fails",
            base.replace("## Upstream Fit", "<!-- ## Upstream Fit -->"),
            False,
        ),
        (
            "bare N/A receipt fails",
            base.replace(VALIDATION_STATEMENT, "> **Validation Statement:** N/A"),
            False,
        ),
    ]
    failed = 0
    for name, body, should_pass in cases:
        passed = not validate(body, template)
        if passed == should_pass:
            print(f"ok   {name}")
        else:
            failed += 1
            print(
                f"FAIL {name}: expected {'pass' if should_pass else 'failure'}, got {validate(body, template)}"
            )
    print(
        "PR template selftest PASS"
        if failed == 0
        else f"PR template selftest FAILED ({failed})"
    )
    return 0 if failed == 0 else 1


def main(argv: list[str]) -> int:
    template = TEMPLATE_PATH.read_text(encoding="utf-8")
    if "--selftest" in argv:
        return selftest(template)
    errors = validate(os.environ.get("PR_BODY", ""), template)
    if not errors:
        print("PR template check passed")
        return 0
    print("PR template check failed:", file=sys.stderr)
    for error in errors:
        print(f"- {error}", file=sys.stderr)
    print(
        "\nFill every section of .github/pull_request_template.md; build/emulator boxes may be "
        "marked `N/A - <justification>` on the same line. The skip-pr-template-check label only "
        "covers exceptional cases.",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

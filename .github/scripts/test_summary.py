"""Write unit test totals per module to the GitHub job summary."""

import os
from pathlib import Path
import xml.etree.ElementTree as ET

FIELDS = ("tests", "failures", "errors", "skipped")


def main():
    root = Path(__file__).resolve().parents[2]
    modules = {}
    for path in sorted(root.glob("**/build/test-results/*/TEST-*.xml")):
        module = path.relative_to(root).parts[: path.relative_to(root).parts.index("build")]
        totals = modules.setdefault(":" + ":".join(module), dict.fromkeys(FIELDS, 0))
        suite = ET.parse(path).getroot()
        for field in FIELDS:
            totals[field] += int(suite.get(field, "0"))

    lines = ["### Unit tests", ""]
    if modules:
        lines += ["| Module | Tests | Failures | Errors | Skipped |", "| --- | ---: | ---: | ---: | ---: |"]
        for module, totals in modules.items():
            lines.append(f"| `{module}` | " + " | ".join(str(totals[field]) for field in FIELDS) + " |")
    else:
        lines.append("No test results were produced.")
    text = "\n".join(lines) + "\n"
    print(text)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as output:
            output.write(text)


if __name__ == "__main__":
    main()

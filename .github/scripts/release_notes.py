"""Summarise the commits since the previous release tag as Markdown release notes."""

import argparse
import os
import re
import subprocess

GROUPS = (
    ("feat", "Features"),
    ("fix", "Fixes"),
    ("perf", "Performance"),
)
CONVENTIONAL = re.compile(r"(?P<type>\w+)(?:\((?P<scope>[^)]+)\))?!?:\s*(?P<subject>.+)")


def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout.strip()


def previous_tag(tag):
    try:
        return git("describe", "--tags", "--abbrev=0", "--match", "v*", "--exclude", tag, "HEAD")
    except subprocess.CalledProcessError:
        return None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True)
    args = parser.parse_args()

    previous = previous_tag(args.tag)
    revisions = f"{previous}..HEAD" if previous else "HEAD"
    log = git("log", "--no-merges", "--format=%s%x1f%h", revisions)

    sections = {title: [] for _, title in GROUPS}
    sections["Other changes"] = []
    titles = dict(GROUPS)
    for line in filter(None, log.splitlines()):
        message, commit = line.split("\x1f")
        match = CONVENTIONAL.fullmatch(message)
        if match:
            scope = f"**{match['scope']}:** " if match["scope"] else ""
            entry = f"- {scope}{match['subject']} ({commit})"
            section = titles.get(match["type"], "Other changes")
        else:
            entry = f"- {message} ({commit})"
            section = "Other changes"
        sections[section].append(entry)

    lines = []
    for title, entries in sections.items():
        if entries:
            lines += [f"### {title}", "", *entries, ""]
    if not lines:
        lines = ["No changes since the previous release.", ""]
    if previous:
        url = f"{os.environ.get('GITHUB_SERVER_URL', 'https://github.com')}/{os.environ.get('GITHUB_REPOSITORY', '')}"
        lines.append(f"**Full changelog**: {url}/compare/{previous}...{args.tag}")
    print("\n".join(lines).rstrip())


if __name__ == "__main__":
    main()

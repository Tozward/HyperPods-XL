#!/usr/bin/env python3
"""Prints the before/after table from bench/baseline and bench/after (or a given pair)."""
import json, sys

def load(path):
    return {row["name"]: row for row in json.load(open(path))}

def main():
    base_dir = sys.argv[1] if len(sys.argv) > 1 else "bench/baseline"
    after_dir = sys.argv[2] if len(sys.argv) > 2 else "bench/after"
    for tag in ("jvm", "device"):
        base = load(f"{base_dir}/{tag}.json")
        after = load(f"{after_dir}/{tag}.json")
        print(f"== {tag}")
        print(f"{'benchmark':30} {'before ns':>10} {'after ns':>10} {'speedup':>8}")
        for row in after.values():
            before = base.get(row["name"])
            if not before or not row["nsPerOp"]:
                continue
            print(f"{row['name']:30} {before['nsPerOp']:10.1f} {row['nsPerOp']:10.1f} "
                  f"{before['nsPerOp'] / row['nsPerOp']:7.2f}x")

if __name__ == "__main__":
    main()

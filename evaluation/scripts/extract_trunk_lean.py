"""Extracts the maximum trunk lean of every repetition in the side-view series (data/trunk_lean.csv).

Usage: python scripts/extract_trunk_lean.py
"""
import csv
import os

import squat_port

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA = os.path.join(BASE, "data")


def main():
    rows = []
    with open(os.path.join(DATA, "series.csv"), encoding="utf-8") as f:
        series = [r for r in csv.DictReader(f) if r["frames_file"] and r["view"] == "side" and r["excluded"] == "no"]
    for s in series:
        analyzer = squat_port.Analyzer()
        rep_no = 0
        for t, ar, lm in squat_port.read(os.path.join(DATA, "frames", s["frames_file"])):
            r = analyzer.process(lm, t, ar)
            if r and r["type"] == "REP":
                rep_no += 1
                rows.append([s["frames_file"], rep_no, f"{r['minK']:.2f}", f"{r['maxLean']:.2f}"])
    with open(os.path.join(DATA, "trunk_lean.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["frames_file", "rep", "min_knee_angle_deg", "max_trunk_lean_deg"])
        w.writerows(rows)
    print(f"{len(rows)} repetitions written to data/trunk_lean.csv")


if __name__ == "__main__":
    main()

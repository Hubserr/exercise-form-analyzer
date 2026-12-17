"""Reproduces the tables and figures of chapter 4 of the thesis.

Usage: python scripts/evaluate.py
Results are written to results/ (CSV tables and PNG figures).
"""
import csv
import os
import random
import re
import statistics as st
from collections import defaultdict
from math import comb

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.ticker as mticker

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA = os.path.join(BASE, "data")
REPLAY = os.path.join(BASE, "replay_out")
RESULTS = os.path.join(BASE, "results")

ERR = {"G": "INSUFFICIENT_DEPTH", "T": "EXCESSIVE_BACK_ROUNDING", "K": "KNEE_VALGUS"}
ERR_PL = {"G": "Niewystarczająca głębokość", "T": "Niekontrolowane pochylenie tułowia", "K": "Koślawienie kolan"}
S_ASSESSED = {"G": {1, 2, 3, 4, 9, 10}, "T": {1, 3, 4, 5, 9}}
CONFIGS = ["base", "v1_0", "depth_90", "trunk_vel_100", "valgus_angle_10", "valgus_one_leg", "front_angle_count",
           "alpha_1.0", "alpha_0.7", "alpha_0.3", "no_hysteresis", "interval_0", "interval_500"]
LOG_LINE = re.compile(r"\d\d-\d\d (\d\d):(\d\d):(\d\d)\.(\d+)\s+\d+\s+\d+ D RepLog\s*: (.*)")


# ---------------------------------------------------------------- data

def read_csv(name):
    with open(os.path.join(DATA, name), encoding="utf-8") as f:
        return list(csv.DictReader(f))


SERIES = {int(r["series"]): r for r in read_csv("series.csv")}
EXPERT = defaultdict(list)
for r in read_csv("expert_ratings.csv"):
    EXPERT[int(r["series"])].append(r["label"].strip().upper())
EXCLUDED = {s for s, r in SERIES.items() if r["excluded"] == "yes"}


def read_log(path):
    rows = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            m = LOG_LINE.match(line.strip())
            if not m:
                continue
            p = m.group(5).split(",")
            rows.append(dict(t=int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3)) + int(m.group(4)) / 1000,
                             rep=int(p[2]), minK=float(p[4]), tv=float(p[5]), vd=float(p[6]),
                             err=set(filter(None, p[7].split("|"))), frames=int(p[9]), median_ms=int(p[10]),
                             max_ms=int(p[11])))
    return rows


def s1s3_reps():
    """S1-S3 (original app version): one log per session, 10 sets of 10 reps."""
    reps = {}
    for s in (1, 2, 3):
        sets, cur = [], []
        for r in read_log(os.path.join(DATA, "replog_s1-s3", f"S{s}.txt")):
            if r["rep"] == 1 and cur:
                sets.append(cur)
                cur = []
            cur.append(r)
        sets.append(cur)
        for i, rows in enumerate(sets, 1):
            reps[(s - 1) * 10 + i] = [dict(minK=r["minK"], tv=r["tv"], vd=r["vd"], err=r["err"], shift=None) for r in rows]
    return reps


S1S3 = s1s3_reps()
_replay_cache = {}


def app_reps(cfg):
    """Repetitions reported by the app for every series: S1-S3 from the original logs, the rest from ReplayRunner."""
    if cfg not in _replay_cache:
        by_file = defaultdict(list)
        with open(os.path.join(REPLAY, f"{cfg}.csv"), encoding="utf-8") as f:
            for p in csv.reader(f):
                if p and p[1] == "REP":
                    by_file[p[0]].append(dict(minK=float(p[4]), tv=float(p[5]), vd=float(p[6]),
                                              err=set(filter(None, p[7].split("|"))),
                                              shift=max(float(p[11]), float(p[12]))))
        reps = dict(S1S3)
        for s, r in SERIES.items():
            if s > 30:
                reps[s] = by_file.get(r["frames_file"], [])
        _replay_cache[cfg] = reps
    return _replay_cache[cfg]


# ---------------------------------------------------------------- design

def assessed(s):
    r = SERIES[s]
    if r["view"] == "front":
        return ["K"]
    if s <= 30:
        idx = int(r["set_in_session"])
        return [e for e in ("G", "T") if idx in S_ASSESSED[e]]
    return ["G"] if r["intended_execution"] == "too shallow" else ["G", "T"]


def group(name):
    if name == "tuning":
        return [s for s in SERIES if s <= 30]
    if name == "test":
        return [s for s in SERIES if SERIES[s]["session"] in ("P1", "P2", "P3", "P4")]
    return [s for s in SERIES if SERIES[s]["session"] == name]


def aligned(s, reps):
    """Pairs expert repetitions with app repetitions. App repetitions the expert did not see are dropped,
    shallowest first (artefacts such as walking up to the phone) and counted as extra; repetitions the app
    did not count are paired with None and counted as missed."""
    labels = EXPERT[s]
    a = list(reps.get(s, []))
    extra = 0
    while len(a) > len(labels):
        a.remove(max(a, key=lambda r: r["minK"]))
        extra += 1
    missed = len(labels) - len(a)
    pairs = list(zip(labels, a)) + [(lab, None) for lab in labels[len(a):]]
    return pairs, extra, missed


def reps_for(err, series, reps):
    out = []
    for s in series:
        if s in EXCLUDED or err not in assessed(s):
            continue
        for i, (lab, a) in enumerate(aligned(s, reps)[0]):
            if "?" in lab:
                continue
            y = err in lab
            if a is None:
                if y:
                    out.append((s, True, False, None, i))
                continue
            out.append((s, y, ERR[err] in a["err"], a, i))
    return out


def counting(series, reps):
    n = extra = missed = 0
    for s in series:
        if s in EXCLUDED:
            continue
        _, x, m = aligned(s, reps)
        n += len(EXPERT[s])
        extra += x
        missed += m
    return n, extra, missed, (n - missed) / (n + extra)


# ---------------------------------------------------------------- metrics

def conf(rows):
    tp = sum(y and p for _, y, p, *_ in rows)
    fp = sum((not y) and p for _, y, p, *_ in rows)
    fn = sum(y and not p for _, y, p, *_ in rows)
    tn = sum((not y) and not p for _, y, p, *_ in rows)
    return tp, fp, fn, tn


def stats(c):
    tp, fp, fn, tn = c
    nan = float("nan")
    return dict(sens=tp / (tp + fn) if tp + fn else nan, spec=tn / (tn + fp) if tn + fp else nan,
                prec=tp / (tp + fp) if tp + fp else nan, f1=2 * tp / (2 * tp + fp + fn) if tp else 0.0)


def bootstrap_ci(rows, B=2000, seed=1):
    """95% CI with resampling of whole series, stratified into series with and without the error."""
    rng = random.Random(seed)
    by = defaultdict(list)
    for r in rows:
        by[r[0]].append(r)
    strata = defaultdict(list)
    for k, v in by.items():
        strata[any(r[1] for r in v)].append(k)
    res = defaultdict(list)
    for _ in range(B):
        smp = [r for ks in strata.values() for k in (rng.choice(ks) for _ in ks) for r in by[k]]
        for k, v in stats(conf(smp)).items():
            res[k].append(v)
    ci = {}
    for k, v in res.items():
        v = sorted(x for x in v if x == x)
        ci[k] = (v[int(0.025 * len(v))], v[int(0.975 * len(v)) - 1])
    return ci


def mcnemar(err, cfg_a, cfg_b, series):
    """Exact McNemar test on repetitions assessed by both variants (keyed by series and position)."""
    def correct(cfg):
        reps = app_reps(cfg)
        d = {}
        for s in series:
            if s in EXCLUDED or err not in assessed(s):
                continue
            for i, (lab, a) in enumerate(aligned(s, reps)[0]):
                if "?" in lab:
                    continue
                d[(s, i)] = (err in lab) == (a is not None and ERR[err] in a["err"])
        return d
    da, db = correct(cfg_a), correct(cfg_b)
    keys = set(da) & set(db)
    improved = sum(db[k] and not da[k] for k in keys)
    worse = sum(da[k] and not db[k] for k in keys)
    n, k = improved + worse, min(improved, worse)
    p = min(1.0, 2 * sum(comb(n, i) for i in range(k + 1)) / 2 ** n) if n else 1.0
    return len(keys), improved, worse, p


def pct(x):
    return "" if x != x else f"{100 * x:.0f}%"


def write(name, header, rows):
    with open(os.path.join(RESULTS, name), "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(header)
        w.writerows(rows)
    print(f"\n== {name}")
    for r in [header] + rows:
        print("  " + " | ".join(str(x) for x in r))


# ---------------------------------------------------------------- thresholds (tab. 4.5, fig. 4.2-4.4)

def feature_rows(err, series, reps, f):
    out = []
    for s in series:
        if s in EXCLUDED or err not in assessed(s):
            continue
        for lab, a in aligned(s, reps)[0]:
            if a is None or "?" in lab:
                continue
            out.append((err in lab, f(a)))
    return out


def at(rows, t):
    tp = sum(y and v > t for y, v in rows)
    fn = sum(y and not v > t for y, v in rows)
    fp = sum((not y) and v > t for y, v in rows)
    tn = sum((not y) and not v > t for y, v in rows)
    return tp / (tp + fn), tn / (tn + fp)


def youden_curve(rows, candidates):
    curve = [(t, *at(rows, t)) for t in candidates]
    best = None
    for t, se, sp in curve:
        if best is None or se + sp - 1 > best[1] + 1e-9:
            best = (t, se + sp - 1, se, sp)
    return curve, best


def plot_curve(curve, marks, xlabel, fname, decimal_comma=False):
    plt.rcParams.update({"font.family": "DejaVu Sans", "font.size": 10,
                         "axes.spines.top": False, "axes.spines.right": False})
    fig, ax = plt.subplots(figsize=(6.3, 3.0), dpi=200)
    x = [c[0] for c in curve]
    ax.plot(x, [c[1] for c in curve], color="#2E6DB4", lw=1.8, label="czułość")
    ax.plot(x, [c[2] for c in curve], color="#D9822B", lw=1.8, ls="--", label="swoistość")
    ax.plot(x, [c[1] + c[2] - 1 for c in curve], color="#333333", lw=1.8, ls=":", label="współczynnik Youdena J")
    xs = sorted(v for v, _ in marks)
    for v, lab in marks:
        ax.axvline(v, color="#888888", lw=1)
        ha = "center" if len(marks) == 1 else ("right" if v == xs[0] else "left")
        ax.annotate(lab, (v, 1.03), xytext=({"right": -3, "left": 3, "center": 0}[ha], 0), textcoords="offset points",
                    ha=ha, va="bottom", fontsize=8.5, color="#444444", annotation_clip=False)
    ax.set_ylim(0, 1.02)
    ax.set_xlabel(xlabel)
    ax.set_ylabel("wartość miary")
    ax.yaxis.set_major_formatter(mticker.PercentFormatter(1.0))
    if decimal_comma:
        ax.xaxis.set_major_formatter(mticker.FuncFormatter(lambda v, p: f"{v:g}".replace(".", ",")))
    ax.grid(axis="y", color="#DDDDDD", lw=0.6)
    ax.legend(loc="lower left", frameon=False, fontsize=8.5, ncol=3, bbox_to_anchor=(0, -0.42))
    fig.tight_layout()
    fig.savefig(os.path.join(RESULTS, fname), bbox_inches="tight")
    plt.close(fig)


def thresholds():
    base = app_reps("base")
    tuning = group("tuning")
    author = group("A_standard") + group("A_dim") + group("A_backlight")
    gated_tv = lambda a: a["tv"] if a["minK"] < 90 else 0.0
    rows = []
    for err, series, f, cands, marks, xlabel, fname, comma in [
        ("G", tuning, lambda a: a["minK"], range(60, 121), [(82, "82° (przyjęty)"), (90, "90° (v1.0)")],
         "próg najmniejszego kąta w kolanie [°]", "fig_4_2_threshold_depth.png", False),
        ("T", tuning, gated_tv, range(40, 181, 2), [(90, "90°/s (przyjęty)"), (100, "100°/s (v1.0)")],
         "próg prędkości pochylania tułowia [°/s]", "fig_4_3_threshold_trunk.png", False),
        ("K", author, lambda a: a["shift"], [x / 100 for x in range(0, 41)], [(0.07, "0,07 (przyjęty)")],
         "próg przesunięcia przyśrodkowego kolana [szerokość bioder]", "fig_4_4_threshold_valgus.png", True)]:
        data = feature_rows(err, series, base, f)
        curve, best = youden_curve(data, cands)
        plot_curve(curve, marks, xlabel, fname, comma)
        plateau = [t for t, se, sp in curve if abs(se + sp - 1 - best[1]) < 1e-9]
        rows.append([err, len(data), sum(y for y, _ in data), best[0], f"{best[1]:.2f}", pct(best[2]), pct(best[3]),
                     f"{min(plateau)}-{max(plateau)}"])
    write("youden_tuning.csv", ["error", "reps", "positives", "best_threshold", "J", "sensitivity", "specificity",
                                "thresholds_with_max_J"], rows)
    # FPPA deviation of the original version on S1-S3 (direction gate check)
    data = feature_rows("K", tuning, base, lambda a: a["vd"])
    write("fppa_s1s3.csv", ["threshold_deg", "sensitivity", "specificity"],
          [[t, *map(pct, at(data, t))] for t in (0, 5, 10)])
    # tab. 4.5: original vs chosen thresholds on the test set
    test = group("test")
    rows = []
    for err, old in (("G", "depth_90"), ("T", "trunk_vel_100"), ("K", "valgus_angle_10")):
        so = stats(conf(reps_for(err, test, app_reps(old))))
        sn = stats(conf(reps_for(err, test, app_reps("base"))))
        rows.append([ERR_PL[err], pct(so["sens"]), pct(so["spec"]), pct(sn["sens"]), pct(sn["spec"])])
    write("tab_4_5_thresholds_test.csv", ["error", "original_sensitivity", "original_specificity",
                                          "chosen_sensitivity", "chosen_specificity"], rows)


# ---------------------------------------------------------------- test set (tab. 4.6-4.8)

def test_set():
    reps = app_reps("base")
    test = group("test")
    rows = []
    for err in "GTK":
        r = reps_for(err, test, reps)
        c, s, ci = conf(r), stats(conf(r)), bootstrap_ci(r)
        rows.append([ERR_PL[err], *c] + [f"{pct(s[k])} ({pct(ci[k][0])}-{pct(ci[k][1])})" for k in ("sens", "spec", "prec", "f1")])
    write("tab_4_6_test_set.csv", ["error", "TP", "FP", "FN", "TN", "sensitivity", "specificity", "precision", "F1"], rows)
    n, extra, missed, acc = counting(test, reps)
    write("counting_test_set.csv", ["reps_expert", "extra", "missed", "accuracy"], [[n, extra, missed, f"{100 * acc:.1f}%"]])

    causes = defaultdict(int)
    for s, y, p, a, _ in reps_for("T", test, reps):
        if y and not p:
            if a is None:
                causes["not counted by the app"] += 1
            elif a["minK"] >= 120:
                causes["movement other than a typical squat"] += 1
            elif a["minK"] >= 90:
                causes["knee angle not below 90 deg (velocity not measured)"] += 1
            elif a["tv"] >= 85:
                causes["velocity just below the threshold (85-90 deg/s)"] += 1
            else:
                causes["slow lean (below 85 deg/s)"] += 1
    write("tab_4_7_trunk_misses.csv", ["cause", "reps"], sorted(causes.items(), key=lambda x: -x[1]))

    rows = []
    for p in ("P1", "P2", "P3", "P4"):
        row = [p]
        for err in "GTK":
            s = stats(conf(reps_for(err, group(p), reps)))
            row.append(f"{pct(s['sens'])} / {pct(s['spec'])}")
        rows.append(row)
    write("tab_4_8_per_participant.csv", ["participant", "depth", "trunk", "valgus"], rows)


# ---------------------------------------------------------------- variants (tab. 4.9-4.11)

def variants(perf):
    test = group("test")
    rows = []
    for err in "GTK":
        row = [ERR_PL[err]]
        for cfg in ("v1_0", "base"):
            r = reps_for(err, test, app_reps(cfg))
            s, ci = stats(conf(r)), bootstrap_ci(r)
            row += [f"{pct(s['sens'])} / {pct(s['spec'])}", f"{pct(s['f1'])} ({pct(ci['f1'][0])}-{pct(ci['f1'][1])})"]
        n, imp, worse, p = mcnemar(err, "v1_0", "base", test)
        row.append(f"{imp}/{worse} of {n}, p = {p:.3f}")
        rows.append(row)
    for cfg in ("v1_0", "base"):
        n, extra, missed, acc = counting(test, app_reps(cfg))
        rows.append([f"counting ({cfg})", f"{100 * acc:.1f}%", f"extra {extra}, missed {missed}"])
    rows.append(["performance GPU/CPU (v1_0)", f"{perf['v1_0_gpu']:.1f} / {perf['v1_0_cpu']:.1f} FPS"])
    rows.append(["performance GPU/CPU (base)", f"{perf['final_gpu']:.1f} / {perf['final_cpu']:.1f} FPS"])
    write("tab_4_9_original_vs_final.csv", ["measure", "v1_0 sens/spec", "v1_0 F1", "final sens/spec", "final F1",
                                            "McNemar improved/worse"], rows)

    rows = []
    for cfg in CONFIGS:
        reps = app_reps(cfg)
        g, t, k = (stats(conf(reps_for(e, test, reps))) for e in "GTK")
        _, extra, missed, _ = counting(test, reps)
        rows.append([cfg, pct(g["f1"]), f"{pct(t['sens'])} / {pct(t['spec'])}", f"{pct(k['sens'])} / {pct(k['spec'])}",
                     pct(k["f1"]), f"{extra} / {missed}"])
    write("tab_4_10_ablation.csv", ["variant", "depth F1", "trunk sens/spec", "valgus sens/spec", "valgus F1",
                                    "extra/missed reps"], rows)
    rows = []
    author = group("A_standard") + group("A_dim") + group("A_backlight")
    for cfg in ("base", "alpha_1.0", "alpha_0.7", "alpha_0.3", "no_hysteresis"):
        reps = app_reps(cfg)
        t = stats(conf(reps_for("T", author, reps)))
        _, extra, missed, _ = counting(author, reps)
        rows.append([cfg, f"{pct(t['sens'])} / {pct(t['spec'])}", f"{extra} / {missed}"])
    write("ablation_author_sessions.csv", ["variant", "trunk sens/spec", "extra/missed reps"], rows)
    trunk_lean_criteria()


def trunk_lean_criteria():
    """Tab. 4.11: offline analysis of trunk-lean criteria (side view, test set)."""
    lean = {}
    for r in read_csv("trunk_lean.csv"):
        lean[(r["frames_file"], int(r["rep"]))] = float(r["max_trunk_lean_deg"])
    reps = app_reps("base")
    for s, rs in reps.items():
        if s > 30:
            for i, a in enumerate(rs, 1):
                a["lean"] = lean.get((SERIES[s]["frames_file"], i))
    speed = lambda a: a["tv"] if a["minK"] < 90 else 0.0

    def labelled(series, rule):
        out = []
        for s in series:
            if s in EXCLUDED or "T" not in assessed(s):
                continue
            for lab, a in aligned(s, reps)[0]:
                if a is None or "?" in lab:
                    continue
                out.append((s, "T" in lab, rule(s, a), None))
        return out

    def correct_side_reps(series):
        return [a for s in series if s not in EXCLUDED and SERIES[s]["view"] == "side"
                and SERIES[s]["intended_execution"] == "correct" for _, a in aligned(s, reps)[0] if a is not None]

    def personal(series, delta):
        base_reps = correct_side_reps(series)
        return labelled(series, lambda s, a: a["lean"] > st.median(b["lean"] for b in base_reps if b is not a) + delta
                        or speed(a) > 100)

    def youden(rows):
        tp, fp, fn, tn = conf(rows)
        return tp / (tp + fn) + tn / (tn + fp) - 1

    author = group("A_standard") + group("A_dim") + group("A_backlight")
    test = group("test")
    best = max(range(10, 91), key=lambda t: (youden(labelled(author, lambda s, a, t=t: a["lean"] > t)), -t))
    criteria = [("speed > 100 deg/s", labelled(test, lambda s, a: speed(a) > 100)),
                ("speed > 90 deg/s", labelled(test, lambda s, a: speed(a) > 90)),
                (f"fixed lean > {best} deg (tuned on author sessions)", labelled(test, lambda s, a: a["lean"] > best))]
    lopo, deltas = [], []
    for hold in ("P1", "P2", "P3", "P4"):
        train = [p for p in ("P1", "P2", "P3", "P4") if p != hold]
        d = max(range(2, 21), key=lambda d: (youden([r for p in train for r in personal(group(p), d)]), -d))
        deltas.append(d)
        lopo += personal(group(hold), d)
    criteria.append((f"lean > personal norm + delta or speed > 100 (LOPO, delta {min(deltas)}-{max(deltas)} deg)", lopo))
    rows = []
    for name, r in criteria:
        s = stats(conf(r))
        rows.append([name, pct(s["sens"]), pct(s["spec"]), pct(s["f1"])])
    write("tab_4_11_trunk_lean_criteria.csv", ["criterion", "sensitivity", "specificity", "F1"], rows)
    rows = []
    for p in ("P1", "P2", "P3", "P4"):
        ok = [a["lean"] for a in correct_side_reps(group(p))]
        rows.append([p, f"{min(ok):.0f}-{max(ok):.0f}"])
    write("trunk_lean_correct_reps.csv", ["participant", "max trunk lean in correct reps [deg]"], rows)


# ---------------------------------------------------------------- conditions (tab. 4.12)

def conditions():
    reps = app_reps("base")
    rows = []
    for ses in ("A_standard", "A_dim", "A_backlight", "A_45deg"):
        row = [ses]
        for err in "GTK":
            s = stats(conf(reps_for(err, group(ses), reps)))
            row.append(f"{pct(s['sens'])} / {pct(s['spec'])}")
        row.append(f"{100 * counting(group(ses), reps)[3]:.1f}%")
        rows.append(row)
    write("tab_4_12_conditions.csv", ["session", "depth", "trunk", "valgus", "counting"], rows)


# ---------------------------------------------------------------- performance (tab. 4.13)

def performance():
    def summary(name, rows, indices):
        fps = [rows[i]["frames"] / (rows[i]["t"] - rows[i - 1]["t"]) for i in indices]
        med = st.median(rows[i]["median_ms"] for i in indices)
        mean = st.mean(fps)
        return [name, f"{mean:.1f} ({min(fps):.1f}-{max(fps):.1f})", f"{med:.0f} ({max(rows[i]['max_ms'] for i in indices)})",
                f"{1000 / mean:.0f}", f"{med + 1000 / mean:.0f}"], mean
    out, perf = [], {}
    for name in ("final_gpu", "final_cpu"):
        rows = read_log(os.path.join(DATA, "performance", f"{name}.txt"))
        r, perf[name] = summary(name, rows, range(1, len(rows)))
        out.append(r)
    g = read_log(os.path.join(DATA, "performance", "v1_0_gpu_30min.txt"))[:20]
    r, perf["v1_0_gpu"] = summary("v1_0_gpu", g, [i for i in range(1, 20) if i != 10])
    out.append(r)
    c = read_log(os.path.join(DATA, "performance", "v1_0_cpu.txt"))
    r, perf["v1_0_cpu"] = summary("v1_0_cpu", c, range(1, 10))
    out.append(r)
    write("tab_4_13_performance.csv", ["run", "FPS mean (range)", "processing ms median (max)",
                                       "smoothing delay ms", "processing latency ms"], out)
    return perf


def main():
    os.makedirs(RESULTS, exist_ok=True)
    thresholds()
    test_set()
    perf = performance()
    variants(perf)
    conditions()


if __name__ == "__main__":
    main()

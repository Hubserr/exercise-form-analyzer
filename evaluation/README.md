# Evaluation data and scripts

Data and scripts used to evaluate the application in chapter 4 of the thesis. Running the
scripts reproduces every table and figure of that chapter.

## Contents

```
evaluation/
├── data/
│   ├── participants.csv     participants (anonymised: A = author, P1–P4)
│   ├── series.csv           every rated series: session, view, intended execution,
│   │                        recording conditions, role of the data, frame file
│   ├── expert_ratings.csv   expert rating of every repetition
│   ├── trunk_lean.csv       max trunk lean per repetition (side view), see below
│   ├── frames/              raw landmark recordings of the rated series (frames_*.csv)
│   ├── replog_s1-s3/        RepLog of sessions S1–S3 (original app version)
│   └── performance/         RepLog of the performance measurements (GPU / CPU)
├── replay_out/              ReplayRunner output for every configuration
├── scripts/
│   ├── evaluate.py          computes all tables and figures of chapter 4
│   ├── extract_trunk_lean.py
│   └── squat_port.py        Python port of the analyser used only by extract_trunk_lean.py
└── results/                 generated tables (CSV) and figures (PNG)
```

### Sessions and data split

| Session | Participant | Conditions | Role |
|---|---|---|---|
| S1–S3 | A | original app version, 10 sets × 10 reps | tuning of the depth and trunk thresholds |
| A_standard, A_dim, A_backlight | A | 280 lx / 0 lx / 110 lx (light behind the participant) | tuning of the valgus threshold, robustness |
| A_45deg | A | body rotated by about 45° to the camera | robustness |
| P1–P4 | P1–P4 | 280 lx, perpendicular view | test set (not used for any parameter) |

Only the series included in the study are published. Trial, interrupted and repeated series
recorded during the sessions are not part of the data set. One additional, irregular series of
P2 was rated by the expert but excluded from the analysis (`excluded = yes` in `series.csv`).
Within the published series nothing was removed: repetitions counted by the app but not seen
by the expert (e.g. when walking up to the phone after the set) are reported as extra
repetitions.

### Expert ratings

Every repetition was rated by an independent physiotherapy professional who did not see the
app verdicts (the verdict panel was covered and the sound muted). Codes:

| Code | Meaning | Compared with the app |
|---|---|---|
| G | insufficient depth (hip above the knee at the bottom) | yes (side view) |
| T | sudden, uncontrolled forward trunk lean at the bottom | yes (side view, not in the too-shallow series) |
| K | knee valgus (one or both knees moving inwards) | yes (front view) |
| Z | rounded back or slow trunk lean | no (treated as no T) |
| P | heels lifting | no |
| ? | cannot be assessed | repetition skipped |
| (empty) | correct | |

### Frame recordings

`frames_<date>_<time>.csv` contains, for every camera frame, the timestamp, the image aspect
ratio and the raw (unsmoothed) coordinates x, y and visibility of landmarks 11, 12 and 23–28
(shoulders, hips, knees, ankles). The files contain no images.

### ReplayRunner output

One line per repetition: frame file, type, repetition number, view, minimum knee angle [°],
max trunk lean velocity in the deep phase [°/s], max FPPA deviation [°], detected errors,
FPPA deviation of the left / right / chosen leg [°], medial knee shift of the left / right leg
[hip widths].

| Configuration | Change compared with the final version |
|---|---|
| `base` | final version |
| `v1_0` | original version (depth 90°, trunk 100°/s, one-leg FPPA, front counting by knee angle) |
| `depth_90` | depth threshold 90° |
| `trunk_vel_100` | trunk velocity threshold 100°/s |
| `valgus_angle_10` | valgus from the FPPA deviation ≥ 10° of both legs |
| `valgus_one_leg` | valgus from the FPPA deviation of one leg |
| `front_angle_count` | front view counted by the knee angle instead of the hip drop |
| `alpha_1.0`, `alpha_0.7`, `alpha_0.3` | smoothing factor |
| `no_hysteresis` | no hysteresis of the side-view state machine (front view unchanged) |
| `interval_0`, `interval_500` | minimum interval between repetitions 0 / 500 ms |

## Reproducing the results

Requirements: Python 3.9+ and matplotlib (`pip install matplotlib`).

```
python scripts/evaluate.py
```

The script prints all tables and writes them to `results/`:

| File | Thesis |
|---|---|
| `fig_4_2_threshold_depth.png`, `fig_4_3_threshold_trunk.png`, `fig_4_4_threshold_valgus.png`, `youden_tuning.csv` | fig. 4.2–4.4, section 4.3 |
| `tab_4_5_thresholds_test.csv` | tab. 4.5 |
| `tab_4_6_test_set.csv`, `counting_test_set.csv` | tab. 4.6 |
| `tab_4_7_trunk_misses.csv` | tab. 4.7 |
| `tab_4_8_per_participant.csv` | tab. 4.8 |
| `tab_4_9_original_vs_final.csv` | tab. 4.9 |
| `tab_4_10_ablation.csv`, `ablation_author_sessions.csv` | tab. 4.10 |
| `tab_4_11_trunk_lean_criteria.csv`, `trunk_lean_correct_reps.csv` | tab. 4.11 |
| `tab_4_12_conditions.csv` | tab. 4.12 |
| `tab_4_13_performance.csv` | tab. 4.13 |

Confidence intervals: bootstrap with resampling of whole series (2000 samples, stratified into
series with and without the error, fixed seed). Paired comparison: exact McNemar test.

### Regenerating the ReplayRunner output

`replay_out/` can be regenerated from the frame recordings with the app code:

```
REPLAY_DIR=evaluation/data/frames ./gradlew :app:testDebugUnitTest --tests "*ReplayRunner*"
```

The output is written to `evaluation/data/frames/out/`.

### Trunk lean per repetition

The app does not log the trunk lean angle, so `trunk_lean.csv` is produced by a Python port of
the analyser (`squat_port.py`). In the side view its repetition segmentation matches the
ReplayRunner output. To regenerate the file:

```
python scripts/extract_trunk_lean.py
```

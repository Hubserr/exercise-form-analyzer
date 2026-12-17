"""Simplified Python port of SquatAnalyzer used only to extract the maximum trunk lean per repetition (side view).
Repetition segmentation in the side view matches the ReplayRunner output of the app code."""
import csv
import math
import sys

IDX = [11, 12, 23, 24, 25, 26, 27, 28]
LEFT = dict(shoulder=11, hip=23, knee=25, ankle=27)
RIGHT = dict(shoulder=12, hip=24, knee=26, ankle=28)


class Cfg:
    minVisibility = 0.5
    standing = 160.0
    descending = 150.0
    hyst = 5.0
    depth = 90.0
    valgus = 10.0
    trunkVel = 100.0
    trunkMaxKnee = 90.0
    frontRatio = 0.20
    stableFrames = 5
    minInterval = 1000
    maxSkipped = 15
    alpha = 0.5
    bothLegs = True


def angle_at(a, v, b, ar):
    v1x, v1y = (a[0] - v[0]) * ar, a[1] - v[1]
    v2x, v2y = (b[0] - v[0]) * ar, b[1] - v[1]
    l1, l2 = math.hypot(v1x, v1y), math.hypot(v2x, v2y)
    if l1 < 1e-9 or l2 < 1e-9:
        return None
    c = max(-1.0, min(1.0, (v1x * v2x + v1y * v2y) / (l1 * l2)))
    return math.degrees(math.acos(c))


def from_vertical(u, l, ar):
    dx, dy = (u[0] - l[0]) * ar, u[1] - l[1]
    ln = math.hypot(dx, dy)
    if ln < 1e-9:
        return None
    return math.degrees(math.acos(max(-1.0, min(1.0, -dy / ln))))


def seg(a, b, ar):
    return math.hypot((a[0] - b[0]) * ar, a[1] - b[1])


def offset(knee, hip1, hip2, ar):
    cx = (hip1[0] + hip2[0]) / 2
    sign = 1.0 if hip1[0] >= cx else -1.0
    return (knee[0] - cx) * sign * ar


class Analyzer:
    def __init__(self, cfg=Cfg):
        self.c = cfg
        self.prev = None
        self.phase = 'STANDING'
        self.rep = 0
        self.view = 'SIDE'
        self.pend = None
        self.pendN = 0
        self.base = {}
        self.repSide = None
        self.lastRep = None
        self.repStart = None
        self.skipped = 0
        self.pLean = None
        self.pLeanT = None
        self.clear()

    def clear(self):
        self.minK = float('inf')
        self.vChosen = 0.0
        self.vL = self.vR = 0.0
        self.sL = self.sR = 0.0
        self.tv = 0.0
        self.tvFull = 0.0
        self.err = set()
        self.maxLean = 0.0
        self.leanStart = None
        self.leanAtMinK = 0.0

    def vis(self, lm, s):
        return min(lm[s['shoulder']][2], lm[s['hip']][2], lm[s['knee']][2], lm[s['ankle']][2])

    def other(self, s):
        return RIGHT if s is LEFT else LEFT

    def side_for(self, lm):
        if not lm:
            return None
        if self.phase == 'STANDING' or self.repSide is None:
            l, r = self.vis(lm, LEFT), self.vis(lm, RIGHT)
            if max(l, r) < self.c.minVisibility:
                return None
            return LEFT if l >= r else RIGHT
        return self.repSide if self.vis(lm, self.repSide) >= self.c.minVisibility else None

    def smooth(self, lm):
        if self.prev is None:
            res = lm
        else:
            a = self.c.alpha
            res = {k: (a * v[0] + (1 - a) * self.prev[k][0], a * v[1] + (1 - a) * self.prev[k][1], v[2]) for k, v in lm.items()}
        self.prev = res
        return res

    def process(self, lm, t, ar):
        out = None
        side = self.side_for(lm)
        if side is None:
            self.prev = None
            self.pLean = None
            if self.phase != 'STANDING':
                self.skipped += 1
                if self.skipped >= self.c.maxSkipped:
                    self.phase = 'STANDING'
                    self.repSide = None
                    self.repStart = None
                    self.skipped = 0
                    self.clear()
            return None
        self.skipped = 0
        lm = self.smooth(lm)
        sh, h1, kn, an = lm[side['shoulder']], lm[side['hip']], lm[side['knee']], lm[side['ankle']]
        h2 = lm[self.other(side)['hip']]
        k = angle_at(h1, kn, an, ar)
        if k is None:
            return None
        hipW = max(seg(h1, h2, ar), 0.01)
        off = offset(kn, h1, h2, ar)
        lean = from_vertical(sh, h1, ar)
        vel = 0.0
        if lean is not None and self.pLean is not None and self.pLeanT is not None and t > self.pLeanT:
            vel = (lean - self.pLean) / (t - self.pLeanT) * 1000.0
        self.pLean, self.pLeanT = lean, t
        if self.phase == 'STANDING':
            leg = seg(h1, an, ar)
            if leg > 0:
                obs = 'FRONT' if hipW / leg > self.c.frontRatio else 'SIDE'
                if obs == self.view:
                    self.pend, self.pendN = None, 0
                else:
                    if obs == self.pend:
                        self.pendN += 1
                    else:
                        self.pend, self.pendN = obs, 1
                    if self.pendN >= self.c.stableFrames:
                        self.view, self.pend, self.pendN = obs, None, 0
        mode = self.view
        active = set()
        if self.phase != 'STANDING' and lean is not None:
            self.maxLean = max(self.maxLean, lean)
            if k <= self.minK:
                self.leanAtMinK = lean
        if self.phase != 'STANDING':
            self.tvFull = max(self.tvFull, vel)
            if k < self.c.trunkMaxKnee:
                self.tv = max(self.tv, vel)
            if mode == 'SIDE' and self.tv > self.c.trunkVel:
                active.add('EXCESSIVE_BACK_ROUNDING')
        if self.phase == 'STANDING':
            for s in (LEFT, RIGHT):
                if self.vis(lm, s) < self.c.minVisibility:
                    continue
                a = angle_at(lm[s['hip']], lm[s['knee']], lm[s['ankle']], ar)
                if a is None:
                    continue
                if a >= self.c.standing:
                    self.base[id(s)] = (a, offset(lm[s['knee']], lm[s['hip']], lm[self.other(s)['hip']], ar))
            if k < self.c.descending:
                self.phase = 'DESCENDING'
                self.repSide = side
                self.repStart = t
                self.minK = k
                self.leanStart = lean
        elif self.phase == 'DESCENDING':
            self.minK = min(self.minK, k)
            if mode == 'FRONT':
                b = self.base.get(id(side), (180.0, 0.0))
                if off < b[1]:
                    self.vChosen = max(self.vChosen, b[0] - k)
                for s in (LEFT, RIGHT):
                    if self.vis(lm, s) < self.c.minVisibility:
                        continue
                    a = angle_at(lm[s['hip']], lm[s['knee']], lm[s['ankle']], ar)
                    if a is None:
                        continue
                    o = offset(lm[s['knee']], lm[s['hip']], lm[self.other(s)['hip']], ar)
                    bb = self.base.get(id(s), (180.0, 0.0))
                    if o >= bb[1]:
                        continue
                    d, sh_ = bb[0] - a, (bb[1] - o) / hipW
                    if s is LEFT:
                        self.vL, self.sL = max(self.vL, d), max(self.sL, sh_)
                    else:
                        self.vR, self.sR = max(self.vR, d), max(self.sR, sh_)
            if k > self.minK + self.c.hyst:
                self.phase = 'ASCENDING'
                if mode == 'SIDE' and self.minK > self.c.depth:
                    active.add('INSUFFICIENT_DEPTH')
                vd = max(self.vL, self.vR) if self.c.bothLegs else self.vChosen
                if mode == 'FRONT' and vd >= self.c.valgus:
                    active.add('KNEE_VALGUS')
        self.err |= active
        if self.phase == 'ASCENDING' and k >= self.c.standing:
            vd = max(self.vL, self.vR) if self.c.bothLegs else self.vChosen
            rec = dict(mode=mode, minK=self.minK, tv=self.tv, vd=vd, err='|'.join(sorted(self.err)),
                       vL=self.vL, vR=self.vR, vC=self.vChosen, sL=self.sL, sR=self.sR, t=t,
                       maxLean=self.maxLean, leanStart=self.leanStart or 0.0, leanAtMinK=self.leanAtMinK,
                       side='L' if self.repSide is LEFT else 'R')
            if self.lastRep is not None and t - self.lastRep < self.c.minInterval:
                rec['type'] = 'SKIP'
            else:
                self.rep += 1
                self.lastRep = t
                rec['type'] = 'REP'
            rec['n'] = self.rep
            out = rec
            self.phase = 'STANDING'
            self.repSide = None
            self.repStart = None
            self.clear()
        return out


def read(path):
    for r in csv.DictReader(open(path)):
        t, ar = int(r['timestampMs']), float(r['aspectRatio'])
        if r['x11'] == '':
            yield t, ar, {}
        else:
            yield t, ar, {i: (float(r[f'x{i}']), float(r[f'y{i}']), float(r[f'v{i}'])) for i in IDX}


if __name__ == '__main__':
    a = Analyzer()
    for t, ar, lm in read(sys.argv[1]):
        r = a.process(lm, t, ar)
        if r:
            print(f"{r['type']},{r['n']},{r['mode']},{r['minK']:.2f},{r['tv']:.2f},{r['vd']:.2f},{r['err']},"
                  f"{r['vL']:.2f},{r['vR']:.2f},{r['vC']:.2f},{r['sL']:.4f},{r['sR']:.4f},side={r['side']}")

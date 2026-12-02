"""Tagalong stage C: fuse RX4 sound direction with camera person tracks.

Pure standard library, so the SAME file runs on the phone (Chaquopy, called from CvActivity)
and on the laptop (tools/replay_fusion.py). Do not add numpy or Android-only code here.

Conventions
- Time: seconds, one clock (Android SystemClock.elapsedRealtime). Frames use the camera
  sensor timestamp when it is on that clock, DOA uses the RX4 result time. No latency
  compensation (prototype decision).
- Raw DOA: RX4 angle_deg, clockwise from microphone U7/M0 (array frame).
- Camera bearing: 0 = image centre, + = right. Calibration maps raw DOA into this frame:
      cam = wrap180(s * raw - offset),  s = -1 if mirror else +1
- A rejected RX4 window (valid=False) is never used as 0 deg; it is simply not a vote.
- No motor commands: steer_deg is for display and logs only.

Lock strategies (both run every frame; config "strategy" picks the one that steers):
- "score" (default): over the last 2 s, each valid DOA votes for the track whose bearing is
  within tol of it. Lock when there are >= 4 votes-worth of valid DOA, one track has >= 70 %
  of them and the runner-up <= 20 %. A different track meeting the same rule takes over.
- "simple" (baseline): the track nearest the 1 s sound median (within tol) stays the same
  candidate for 1.5 s -> lock.
Both: the target is dropped when its track is unseen for 1 s; then steering falls back to sound.
Manual: add_frame(select=track_id) locks that person in both strategies and PINS it: sound cannot
lock or switch away while it is held or being recovered. Config sound_select=False turns sound
locking off entirely (manual select + re-ID only; sound is still shown and used for unlocked steering).

Stage D, re-identification (both strategies): while locked, the target's colour descriptor
("app" from the phone, only "clean" boxes: fully in view, not occluded) is learned into a template.
When the target is lost, the lock remembers it for reid_memory_s. A NEW track (not one seen next to
the target) whose descriptor matches the template (Bhattacharyya similarity >= reid_min_sim, ahead of
the next person by reid_margin, reid_confirm frames in a row) gets the lock back WITHOUT sound
(event "reid"). If the old track id itself comes back, it is re-locked at once. Sound can still lock
someone in the meantime (normal lock rule).
"""
import json
import math
from collections import Counter, deque

DEFAULTS = {
    "strategy": "score",
    "tol_deg": 20.0,          # DOA-to-person match tolerance (both strategies)
    "median_s": 1.0,          # sound median window (unlocked steering, simple strategy)
    "score_window_s": 2.0,
    "score_min_valid": 4,
    "score_min_share": 0.7,
    "score_max_second": 0.2,
    "simple_hold_s": 1.5,
    "lost_s": 1.0,            # unlock when the target track is unseen this long
    "frame_match_s": 0.5,     # a DOA is compared with the nearest frame within this time
    "calib_min_pairs": 8,
    "calib_min_spread_deg": 15.0,  # bearing spread needed to decide the mirror (direction) setting
    "history_s": 15.0,
    "sound_select": True,     # False: sound never locks/switches anyone (manual select + re-ID only)
    "reid": True,
    "reid_memory_s": 30.0,    # how long a lost target is remembered
    "reid_min_sim": 0.70,     # appearance similarity needed (histogram intersection, 0..1)
    "reid_margin": 0.05,      # best candidate must beat the second by this much
    "reid_other_margin": 0.10,  # ...and look this much more like the target than like any person seen next to it
    "reid_confirm": 3,        # frames in a row
    "reid_min_learn": 3,      # clean observations needed before the template is used
    "reid_learn": 0.1,        # template running-average rate (after the first 10 observations)
    # 2026-11-24 log: two people crossed, the tracker swapped ids, the lock followed the wrong person
    # and the template learned him. Guards (all relative to the target's own typical similarity
    # "self_ref" = median of its recent clean observations, once >= reid_self_min_n of them):
    "reid_self_min_n": 10,
    "reid_learn_drop": 0.15,  # do not learn an observation below self_ref - this
    "reid_swap_drop": 0.25,   # target track below self_ref - this ... (0.20 also fired when people turned; 0.30 x4 missed the crossing)
    "reid_swap_frames": 3,    # ... on this many clean frames in a row = id swap suspected
    "reid_thr_cap": 0.05,     # re-ID threshold never above self_ref - this (else the target could never come back)
}

APP_BINS = 21  # per body region (v2: 8 hues x 2 saturations + 5 grey levels); 3 regions


def _region_bins(n):
    return APP_BINS if n % APP_BINS == 0 else 27  # 27 = v1 descriptor (logs from 0.3-1124-1648)


def app_sim(a, b):
    """Histogram intersection per body band (0..1); result = (mean + worst band) / 2, so one clearly
    different body part (other trousers) pulls the score down instead of being averaged away.
    v1 used the Bhattacharyya coefficient, which scored ~0.9 even for people in different colours."""
    if a is None or b is None or len(a) != len(b) or not a:
        return 0.0
    nb = _region_bins(len(a))
    regions = len(a) // nb
    if not regions:
        return 0.0
    per = [sum(min(a[i], b[i]) for i in range(r * nb, (r + 1) * nb)) for r in range(regions)]
    return 0.5 * (sum(per) / regions + min(per))


def wrap180(a):
    return (a + 180.0) % 360.0 - 180.0


def _median(sorted_vals):
    n = len(sorted_vals)
    return sorted_vals[n // 2] if n % 2 else 0.5 * (sorted_vals[n // 2 - 1] + sorted_vals[n // 2])


def circ_median(vals):
    """Median of angles, unwrapped around their circular mean."""
    if not vals:
        return None
    s = sum(math.sin(math.radians(v)) for v in vals)
    c = sum(math.cos(math.radians(v)) for v in vals)
    ref = math.degrees(math.atan2(s, c))
    return wrap180(ref + _median(sorted(wrap180(v - ref) for v in vals)))


class _Lock:
    """Shared target bookkeeping: lock, takeover, loss, appearance template and re-ID."""

    def __init__(self, fusion):
        self.f = fusion
        self.target = None
        self.last_seen = None
        self.locked_at = None
        self.last_bearing = None
        self.tmpl = None        # learned appearance of the target
        self.tmpl_n = 0
        self.others = {}        # track id -> last time seen NEXT TO the target (so: not the target)
        self.mem = None         # {"id", "t", "bearing"} while a lost target is remembered
        self.reid_cand = None
        self.reid_n = 0
        self.reid_best = None   # (sim, tid) of the best candidate this frame, for display/logs
        self.pinned = False     # chosen by hand: sound may not lock/switch away while it is held/remembered
        self.self_sims = deque(maxlen=60)  # template vs the target's own clean observations
        self.other_apps = {}    # tid -> (t, descriptor) of people seen next to the target
        self.swap_n = 0         # clean frames in a row where the target track no longer looks like the target
        self.bad = {}           # track id -> descriptor: ids found to hold someone else after a swap (never re-ID'd)

    def sound_may_lock(self):
        return self.f.cfg["sound_select"] and not self.pinned

    def self_ref(self):
        """The target's typical similarity to its own template, or None until enough observations."""
        if len(self.self_sims) < self.f.cfg["reid_self_min_n"]:
            return None
        return _median(sorted(self.self_sims))

    def reid_threshold(self):
        """(threshold, other_hi, raw): absolute floor, raised above how much the template resembles people
        seen next to the target, but capped below the target's own typical similarity."""
        cfg = self.f.cfg
        other_hi = max((app_sim(self.tmpl, v) for _, v in self.other_apps.values()), default=0.0)
        raw = max(cfg["reid_min_sim"], other_hi + cfg["reid_other_margin"])
        ref = self.self_ref()
        thr = raw if ref is None else max(cfg["reid_min_sim"], min(raw, ref - cfg["reid_thr_cap"]))
        return thr, other_hi, raw

    def _set_target(self, t, tid, why, events, kind=None):
        if tid != self.target:
            ev = kind or ("lock" if self.target is None else "switch")
            frm = self.mem["id"] if (kind == "reid" and self.mem) else self.target
            events.append({"strategy": self.name, "event": ev, "from": frm, "to": tid, "t": t, "why": why})
            if kind != "reid":
                # A sound lock on someone else starts a new template; keep it if the new track looks the same.
                v = self.f.app.get(tid)
                if self.tmpl is None or v is None or app_sim(self.tmpl, v) < self.f.cfg["reid_min_sim"]:
                    self.tmpl, self.tmpl_n = None, 0
                    self.self_sims.clear()
                self.others = {}
                self.other_apps = {}
                self.bad = {}
                self.pinned = kind == "manual"
            self.target = tid
            self.locked_at = t
            self.mem = None
            self.reid_cand, self.reid_n = None, 0
            self.swap_n = 0
        self.last_seen = t

    def _learn(self, v):
        cfg = self.f.cfg
        if self.tmpl is None:
            self.tmpl, self.tmpl_n = list(v), 1
        else:
            a = cfg["reid_learn"] if self.tmpl_n >= 10 else 1.0 / (self.tmpl_n + 1)
            self.tmpl = [(1.0 - a) * x + a * y for x, y in zip(self.tmpl, v)]
            self.tmpl_n += 1

    def _swap(self, t, bearings, s_target, events):
        """The locked track stopped looking like the target (tracker id swap when people cross).
        Move the lock to the visible person who looks like the template, else remember the target and
        search, excluding the track that now holds the old id."""
        cfg = self.f.cfg
        wrong = self.target
        thr = self.reid_threshold()[0]
        best = None
        for tid in bearings:
            v = self.f.app.get(tid)
            if tid == wrong or v is None or not self.f.clean.get(tid):
                continue
            sim = app_sim(self.tmpl, v)
            if best is None or sim > best[0]:
                best = (sim, tid)
        wv = self.f.app.get(wrong)
        self.swap_n = 0
        self.bad[wrong] = wv
        if best is not None and best[0] >= thr and best[0] - s_target >= cfg["reid_other_margin"]:
            events.append({"strategy": self.name, "event": "swap", "from": wrong, "to": best[1], "t": t,
                           "why": "id swap: #%d now %.2f, #%d %.2f" % (wrong, s_target, best[1], best[0])})
            self.others.pop(best[1], None)
            self.other_apps.pop(best[1], None)
            self.others[wrong] = t
            if wv is not None:
                self.other_apps[wrong] = (t, wv)
            self.target = best[1]
            self.locked_at = t
            self.last_seen = t
            self.last_bearing = bearings[best[1]]
            return
        events.append({"strategy": self.name, "event": "swap_lost", "from": wrong, "t": t,
                       "why": "id swap: #%d now looks %.2f like the target" % (wrong, s_target)})
        self.mem = {"id": wrong, "t": t, "bearing": self.last_bearing, "swapped": True}
        self.target = None
        self.locked_at = None
        # The real target may hold an id that used to be "next to the target": only ids proven wrong by a
        # swap (this one and earlier ones) stay excluded.
        self.others = {k: t for k in self.bad}
        self.other_apps = {k: (t, v) for k, v in self.bad.items() if v is not None}

    def _observe(self, t, bearings, events):
        """Learn the target's appearance while visible; on loss remember it; while remembered, try re-ID."""
        cfg = self.f.cfg
        self.reid_best = None
        if self.target is not None:
            if self.target in bearings:
                self.last_seen = t
                self.last_bearing = bearings[self.target]
                for tid in bearings:
                    if tid != self.target:
                        self.others[tid] = t
                        ov = self.f.app.get(tid)
                        if ov is not None and self.f.clean.get(tid):
                            self.other_apps[tid] = (t, ov)
                v = self.f.app.get(self.target)
                if v is not None and self.f.clean.get(self.target):
                    s = app_sim(self.tmpl, v) if self.tmpl is not None else None
                    ref = self.self_ref()
                    if ref is not None and s < ref - cfg["reid_swap_drop"]:
                        # Does not look like the target any more: never learn it; after a few frames, a swap.
                        self.swap_n += 1
                        if self.swap_n >= cfg["reid_swap_frames"]:
                            self._swap(t, bearings, s, events)
                    else:
                        self.swap_n = 0
                        if s is not None and self.tmpl_n >= cfg["reid_min_learn"]:
                            self.self_sims.append(s)
                        if ref is None or s >= ref - cfg["reid_learn_drop"]:
                            self._learn(v)
            elif t - self.last_seen > cfg["lost_s"]:
                events.append({"strategy": self.name, "event": "lost", "from": self.target, "t": t})
                if cfg["reid"] and self.tmpl is not None and self.tmpl_n >= cfg["reid_min_learn"]:
                    self.mem = {"id": self.target, "t": t, "bearing": self.last_bearing}
                self.target = None
                self.locked_at = None
        elif self.mem is not None:
            if t - self.mem["t"] > cfg["reid_memory_s"]:
                events.append({"strategy": self.name, "event": "forget", "from": self.mem["id"], "t": t})
                self.mem = None
                self.tmpl, self.tmpl_n = None, 0
                self.reid_cand, self.reid_n = None, 0
                self.pinned = False
                self.self_sims.clear()
                self.other_apps = {}
                self.bad = {}
            else:
                self._try_reid(t, bearings, events)
        keep = t - cfg["reid_memory_s"] - 5.0
        self.others = {k: v for k, v in self.others.items() if v >= keep}
        self.other_apps = {k: v for k, v in self.other_apps.items() if v[0] >= keep}

    def _try_reid(self, t, bearings, events):
        cfg = self.f.cfg
        if self.mem["id"] in bearings and not self.mem.get("swapped"):  # the tracker kept the same id: same person
            self._set_target(t, self.mem["id"], "same track back", events, kind="reid")
            return
        cands = []
        for tid in bearings:
            if tid in self.others:
                continue
            v = self.f.app.get(tid)
            if v is None or not self.f.clean.get(tid):
                continue
            # How much this person looks like someone who was standing next to the target (a known other).
            like_other = max((app_sim(v, ov) for _, ov in self.other_apps.values()), default=0.0)
            cands.append((app_sim(self.tmpl, v), tid, like_other))
        cands.sort(reverse=True)
        if cands:
            self.reid_best = cands[0][:2]
        thr = self.reid_threshold()[0]
        ok = (bool(cands) and cands[0][0] >= thr
              and cands[0][0] - cands[0][2] >= cfg["reid_other_margin"]
              and (len(cands) < 2 or cands[0][0] - cands[1][0] >= cfg["reid_margin"]))
        if not ok:
            self.reid_cand, self.reid_n = None, 0
            return
        sim, tid, _ = cands[0]
        if tid == self.reid_cand:
            self.reid_n += 1
        else:
            self.reid_cand, self.reid_n = tid, 1
        if self.reid_n >= cfg["reid_confirm"]:
            self._set_target(t, tid, "appearance %.2f" % sim, events, kind="reid")

    def info(self, t):
        """Extra per-strategy output: template size and re-ID progress."""
        d = {"tmpl_n": self.tmpl_n, "pinned": self.pinned}
        if self.tmpl is not None:
            thr, other_hi, raw = self.reid_threshold()
            self_med = _median(sorted(self.self_sims)) if self.self_sims else None
            d["app"] = {"thr": round(thr, 3), "other_hi": round(other_hi, 3),
                        "self_med": None if self_med is None else round(self_med, 3),
                        "swap_n": self.swap_n,
                        # True when the people seen so far look too alike for colour re-ID to be trusted
                        # (the threshold had to be capped below what they would need)
                        "ambiguous": raw > thr}
        if self.mem is not None:
            d["reid"] = {"lost_id": self.mem["id"], "since_s": round(t - self.mem["t"], 1), "cand": self.reid_cand, "n": self.reid_n,
                         "best_sim": None if self.reid_best is None else round(self.reid_best[0], 3),
                         "best_id": None if self.reid_best is None else self.reid_best[1]}
        return d


class ScoreLock(_Lock):
    name = "score"

    def update(self, t, bearings, med, events):
        cfg = self.f.cfg
        win = self.f.valid_cam_doas(t - cfg["score_window_s"], t)
        n = len(win)
        votes = Counter()
        for td, a in win:
            m = self.f.match(td, a)
            if m is not None:
                votes[m] += 1
        ranked = votes.most_common(2)
        best_id, best = ranked[0] if ranked else (None, 0)
        second = ranked[1][1] if len(ranked) > 1 else 0
        share = best / n if n else 0.0
        second_share = second / n if n else 0.0
        ok = (n >= cfg["score_min_valid"] and best_id is not None and best_id in bearings
              and share >= cfg["score_min_share"] and second_share <= cfg["score_max_second"])
        if ok and self.sound_may_lock():
            self._set_target(t, best_id, "share %.2f of %d" % (share, n), events)
        self._observe(t, bearings, events)
        state = "locked" if self.target is not None else ("candidate" if best_id is not None else "searching")
        return {"state": state, "target": self.target, "candidate": best_id, "n": n,
                "share": round(share, 3), "second": round(second_share, 3)}


class SimpleLock(_Lock):
    name = "simple"

    def __init__(self, fusion):
        super().__init__(fusion)
        self.cand = None
        self.cand_since = None

    def update(self, t, bearings, med, events):
        cfg = self.f.cfg
        cand = None
        if med is not None and bearings:
            tid, b = min(bearings.items(), key=lambda kv: abs(wrap180(kv[1] - med)))
            if abs(wrap180(b - med)) <= cfg["tol_deg"]:
                cand = tid
        if cand != self.cand:
            self.cand, self.cand_since = cand, t
        held = (t - self.cand_since) if cand is not None else 0.0
        if cand is not None and held >= cfg["simple_hold_s"] and self.sound_may_lock():
            self._set_target(t, cand, "held %.1f s" % held, events)
        self._observe(t, bearings, events)
        state = "locked" if self.target is not None else ("candidate" if cand is not None else "searching")
        return {"state": state, "target": self.target, "candidate": cand, "held_s": round(held, 2)}


class Fusion:
    def __init__(self, config=None):
        self.cfg = dict(DEFAULTS)
        self.cfg.update(config or {})
        self.offset = 0.0
        self.mirror = False
        self.calibrated = False
        self.doas = deque()    # (t, valid, raw_angle, confidence)
        self.frames = deque()  # (t, {track_id: bearing})
        self.locks = {"score": ScoreLock(self), "simple": SimpleLock(self)}
        self.hold_bearing = None
        self.calib = None
        self.app = {}
        self.clean = {}

    # ---- configuration / calibration ----

    def set_config(self, cfg):
        self.cfg.update(cfg)

    def set_calibration(self, offset_deg, mirror):
        self.offset = float(offset_deg)
        self.mirror = bool(mirror)
        self.calibrated = True

    # ---- state snapshot (written into the log header so a log started mid-lock replays exactly) ----

    _LOCK_FIELDS = ("target", "last_seen", "locked_at", "last_bearing", "tmpl", "tmpl_n", "mem",
                    "reid_cand", "reid_n", "pinned", "swap_n")

    def snapshot(self):
        locks = {}
        for name, lk in self.locks.items():
            d = {k: getattr(lk, k) for k in self._LOCK_FIELDS}
            d["self_sims"] = list(lk.self_sims)
            d["others"] = {str(k): v for k, v in lk.others.items()}
            d["other_apps"] = {str(k): [v[0], v[1]] for k, v in lk.other_apps.items()}
            d["bad"] = {str(k): v for k, v in lk.bad.items()}
            if isinstance(lk, SimpleLock):
                d["cand"], d["cand_since"] = lk.cand, lk.cand_since
            locks[name] = d
        return {"locks": locks, "hold_bearing": self.hold_bearing,
                "offset": self.offset, "mirror": self.mirror, "calibrated": self.calibrated,
                "doas": [list(x) for x in self.doas],
                "frames": [[ft, {str(k): b for k, b in br.items()}] for ft, br in self.frames]}

    def restore(self, s):
        for name, d in s.get("locks", {}).items():
            lk = self.locks[name]
            for k in self._LOCK_FIELDS:
                if k in d:
                    setattr(lk, k, d[k])
            lk.self_sims = deque(d.get("self_sims", []), maxlen=lk.self_sims.maxlen)
            lk.others = {int(k): v for k, v in d.get("others", {}).items()}
            lk.other_apps = {int(k): (v[0], v[1]) for k, v in d.get("other_apps", {}).items()}
            lk.bad = {int(k): v for k, v in d.get("bad", {}).items()}
            if isinstance(lk, SimpleLock):
                lk.cand, lk.cand_since = d.get("cand"), d.get("cand_since")
        self.hold_bearing = s.get("hold_bearing")
        self.offset, self.mirror = s.get("offset", self.offset), s.get("mirror", self.mirror)
        self.calibrated = s.get("calibrated", self.calibrated)
        self.doas = deque(tuple(x) for x in s.get("doas", []))
        self.frames = deque((ft, {int(k): b for k, b in br.items()}) for ft, br in s.get("frames", []))

    def to_cam(self, raw):
        return wrap180((-raw if self.mirror else raw) - self.offset)

    def calib_start(self, t):
        self.calib = {"t0": t}

    def calib_finish(self, t):
        """Fit offset (and mirror if the person moved enough) from DOA paired with the ONLY visible track."""
        if self.calib is None:
            return {"ok": False, "why": "not_started"}
        t0, self.calib = self.calib["t0"], None
        pairs = []
        for td, valid, raw, _ in self.doas:
            if not valid or not (t0 <= td <= t):
                continue
            fr = self._nearest_frame(td)
            if fr is not None and len(fr[1]) == 1:
                pairs.append((raw, next(iter(fr[1].values()))))
        cfg = self.cfg
        res = {"ok": False, "pairs": len(pairs), "duration_s": round(t - t0, 1)}
        if len(pairs) < cfg["calib_min_pairs"]:
            res["why"] = "too_few_pairs (need %d valid sound windows while exactly one person is visible)" % cfg["calib_min_pairs"]
            return res
        bs = [b for _, b in pairs]
        spread = max(bs) - min(bs)
        fits = {}
        for s in (1, -1):
            off = circ_median([s * a - b for a, b in pairs])
            resid = sorted(abs(wrap180(s * a - b - off)) for a, b in pairs)
            fits[s] = (off, resid)
        direction_checked = spread >= cfg["calib_min_spread_deg"]
        if direction_checked:
            s = min(fits, key=lambda k: _median(fits[k][1]))
        else:
            s = -1 if self.mirror else 1
        off, resid = fits[s]
        self.set_calibration(off, s == -1)
        res.update({
            "ok": True, "offset_deg": round(off, 2), "mirror": s == -1,
            "direction_checked": direction_checked, "bearing_spread_deg": round(spread, 1),
            "resid_med_deg": round(_median(resid), 1), "resid_p90_deg": round(resid[int(0.9 * (len(resid) - 1))], 1),
            "other_mirror_resid_med_deg": round(_median(fits[-s][1]), 1),
        })
        return res

    # ---- inputs ----

    def add_doa(self, t, valid, raw_angle, confidence=None):
        ok = bool(valid) and raw_angle is not None
        self.doas.append((float(t), ok, float(raw_angle) if ok else None, confidence))
        self._prune(t)

    def add_frame(self, t, tracks, select=None):
        """tracks: list of {"track_id", "bearing_deg", ...}. select: track id picked by hand this frame
        (both strategies lock it, pinned). Returns the fusion state for this frame."""
        t = float(t)
        bearings = {int(tr["track_id"]): float(tr["bearing_deg"]) for tr in tracks}
        # Stage D: optional appearance descriptor + "clean" flag per track (absent in older logs -> no re-ID).
        self.app = {int(tr["track_id"]): tr["app"] for tr in tracks if tr.get("app") is not None}
        self.clean = {int(tr["track_id"]): bool(tr.get("clean")) for tr in tracks}
        self.frames.append((t, bearings))
        self._prune(t)
        med_vals = [a for _, a in self.valid_cam_doas(t - self.cfg["median_s"], t)]
        med = circ_median(med_vals)
        events = []
        out = {"t": round(t, 4), "doa_cam_med": None if med is None else round(med, 2), "doa_n": len(med_vals)}
        if select is not None and int(select) in bearings:
            for lock in self.locks.values():
                lock._set_target(t, int(select), "picked on the centre line", events, kind="manual")
                lock.pinned = True
        for name, lock in self.locks.items():
            d = lock.update(t, bearings, med, events)
            d.update(lock.info(t))
            if lock.target is None and lock.mem is not None:
                d["state"] = "recovering"
            out[name] = d
        active = self.locks[self.cfg["strategy"]]
        if active.tmpl is not None:
            out["app_sim"] = {str(tid): round(app_sim(active.tmpl, v), 3) for tid, v in self.app.items()}
        if active.target is not None:
            if active.target in bearings:
                self.hold_bearing = bearings[active.target]
                steer, src = self.hold_bearing, "target"
            else:
                steer, src = self.hold_bearing, "target_hold"
        elif active.mem is not None and med is None and active.mem["bearing"] is not None:
            # Target remembered but not visible and no sound: keep turning towards where it was last seen.
            steer, src = active.mem["bearing"], "memory"
        elif med is not None:
            steer, src = med, "sound"
        else:
            steer, src = None, "none"
        out.update({"active": self.cfg["strategy"], "target": active.target,
                    "candidate": out[self.cfg["strategy"]]["candidate"],
                    "steer_deg": None if steer is None else round(steer, 2), "steer_src": src,
                    "calibrated": self.calibrated, "calibrating": self.calib is not None, "events": events})
        return out

    # ---- helpers ----

    def valid_cam_doas(self, t0, t1):
        return [(td, self.to_cam(raw)) for td, ok, raw, _ in self.doas if ok and t0 < td <= t1]

    def _nearest_frame(self, td):
        best = None
        for fr in self.frames:
            d = abs(fr[0] - td)
            if d <= self.cfg["frame_match_s"] and (best is None or d < best[0]):
                best = (d, fr)
        return best[1] if best else None

    def match(self, td, cam):
        """Track id this DOA points at (within tol), else None."""
        fr = self._nearest_frame(td)
        if fr is None or not fr[1]:
            return None
        tid, b = min(fr[1].items(), key=lambda kv: abs(wrap180(kv[1] - cam)))
        return tid if abs(wrap180(b - cam)) <= self.cfg["tol_deg"] else None

    def _prune(self, t):
        keep = t - self.cfg["history_s"]
        while self.doas and self.doas[0][0] < keep:
            self.doas.popleft()
        while self.frames and self.frames[0][0] < keep:
            self.frames.popleft()


# ---- module-level API for Chaquopy (one Fusion per process, called from one thread) ----

_F = None


def init(config_json="{}"):
    global _F
    _F = Fusion(json.loads(config_json))
    return json.dumps(_F.cfg)


def set_config(config_json):
    _F.set_config(json.loads(config_json))
    return json.dumps(_F.cfg)


def set_calibration(offset_deg, mirror):
    _F.set_calibration(offset_deg, mirror)


def doa(t, valid, raw_angle, confidence):
    _F.add_doa(t, valid, raw_angle, confidence)


def frame(t, tracks_json, select=None):
    return json.dumps(_F.add_frame(t, json.loads(tracks_json), select))


def calib_start(t):
    _F.calib_start(t)


def snapshot():
    return json.dumps(_F.snapshot())


def calib_finish(t):
    return json.dumps(_F.calib_finish(t))

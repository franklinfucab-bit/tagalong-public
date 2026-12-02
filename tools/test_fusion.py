"""Synthetic check of app/src/main/python/fusion.py (laptop, standard library only).

Scenario (numbers chosen to look like the A3 observations, NOT measured truth):
  0-10 s   one person (track 1) walks -25 -> +25 deg holding the beacon; calibration runs.
  12-30 s  two people: track 1 at -15 deg, track 2 at +15 deg. Beacon with track 2 until 21 s,
           then handed to track 1.
Raw DOA = s * (bearing of beacon holder + offset) with Gaussian noise, outliers and invalid windows.
Run: python -I tools/test_fusion.py   (exit code 0 = all checks pass)
"""
import os
import random
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "python"))
import fusion  # noqa: E402


def scenario(seed, mirror, offset=40.0, noise=8.0, outlier=0.15, valid_p=0.55):
    rng = random.Random(seed)
    f = fusion.Fusion()
    events = []
    doa_dt, frame_dt = 1 / 6.0, 1 / 8.0
    t_doa, t_frame, t = 0.0, 0.0, 0.0
    calib = None
    lock_log = []

    def people(t):
        if t < 10:
            return {1: -25 + 5 * t}, 1
        if t < 12:
            return {}, None
        holder = 2 if t < 21 else 1
        return {1: -15 + rng.gauss(0, 1), 2: 15 + rng.gauss(0, 1)}, holder

    f.calib_start(0.0)
    while t < 30:
        t = min(t_doa, t_frame)
        ppl, holder = people(t)
        if t == t_doa:
            if holder is not None and rng.random() < valid_p:
                true_cam = ppl[holder]
                err = rng.uniform(-60, 60) if rng.random() < outlier else rng.gauss(0, noise)
                raw = fusion.wrap180((-1 if mirror else 1) * (true_cam + offset + err))
                f.add_doa(t, True, raw, 0.5)
            else:
                f.add_doa(t, False, None, None)  # rejected window: never a 0 deg vote
            t_doa += doa_dt
        else:
            out = f.add_frame(t, [{"track_id": k, "bearing_deg": v} for k, v in ppl.items()])
            events += out["events"]
            lock_log.append((t, out["score"]["target"], out["simple"]["target"], out["steer_src"]))
            if calib is None and t >= 10:
                calib = f.calib_finish(t)
            t_frame += frame_dt
    return calib, events, lock_log


def first_time(lock_log, idx, value, after):
    for row in lock_log:
        if row[0] >= after and row[idx] == value:
            return row[0]
    return None


def descriptor(rng, bands, noise=0.15):
    """Fake stage-D v2 descriptor: 3 bands x 21 bins, mass on the given bins plus noise (lighting etc.)."""
    out = []
    for bins in bands:
        h = [rng.random() * noise for _ in range(fusion.APP_BINS)]
        for b in bins:
            h[b] += rng.uniform(0.6, 1.0)
        s = sum(h)
        out += [round(v / s, 3) for v in h]
    return out


# Bins per band (v2: hue*2+sat for colours 0..15, 16..20 = grey levels black..white).
LOOKS = {
    "A": ([1], [18], [10]),    # red shirt, grey belt area, blue jeans
    "B": ([20], [16], [16]),   # white shirt, black trousers
    "C": ([4], [16], [17]),    # green shirt, dark trousers
    "D": ([1], [18], [16]),    # red shirt like A, but black trousers (2 of 3 bands alike)
}


def reid_scenario(seed, returner_looks="A", distractor_returns=False, beacon="A", select_at=None,
                  sound_select=True):
    """0-8 s: A (#1) and B (#2), beacon with `beacon`. 8-14 s: A gone, no sound (B also gone if
    distractor_returns). 14-40 s: #3 (looks like `returner_looks`) and C (#4, new) appear, plus B again
    as NEW track #5 if distractor_returns; still NO sound. select_at: press "pick centre" on #1 then."""
    rng = random.Random(seed)
    f = fusion.Fusion({"sound_select": sound_select})
    f.set_calibration(0.0, False)
    events, log = [], []
    t, t_doa = 0.0, 0.0
    beacon_bearing = {"A": -5.0, "B": 20.0}[beacon]
    while t < 40:
        if t < 8:
            ppl = {1: ("A", -5.0), 2: ("B", 20.0)}
        elif t < 14:
            ppl = {} if distractor_returns else {2: ("B", 20.0)}
        else:
            ppl = {3: (returner_looks, -10.0), 4: ("C", 30.0)}
            ppl.update({5: ("B", 15.0)} if distractor_returns else {2: ("B", 20.0)})
        while t_doa <= t:
            if t_doa < 8 and rng.random() < 0.6:
                f.add_doa(t_doa, True, beacon_bearing + rng.gauss(0, 6), 0.5)
            else:
                f.add_doa(t_doa, False, None, None)
            t_doa += 1 / 6.0
        tracks = [{"track_id": k, "bearing_deg": b + rng.gauss(0, 0.5), "app": descriptor(rng, LOOKS[who]),
                   "clean": True} for k, (who, b) in ppl.items()]
        sel = 1 if (select_at is not None and abs(t - select_at) < 0.1) else None
        out = f.add_frame(t, tracks, sel)
        events += out["events"]
        log.append((t, out["score"]["target"], out["simple"]["target"], out["steer_src"]))
        t += 0.2
    return events, log


def reid_checks():
    failures = 0

    def report(name, good, text):
        nonlocal failures
        failures += not good
        print(f"{name:34s} {text}" + ("" if good else "   <-- FAIL"))

    for seed in range(5):
        for dist in (False, True):
            ev, log = reid_scenario(seed, "A", distractor_returns=dist)
            locked1 = any(r[1] == 1 for r in log if r[0] < 8)
            back = {n: first_time(log, i, 3, 14) for i, n in ((1, "score"), (2, "simple"))}
            wrong = sum(1 for r in log if r[0] >= 8 and (r[1] in (2, 4, 5) or r[2] in (2, 4, 5)))
            report(f"re-ID same person{' +B back as new' if dist else ''} s{seed}",
                   locked1 and all(v is not None and v - 14 < 2.0 for v in back.values()) and wrong == 0,
                   f"lock #1 {locked1}, back on #3 after " + ", ".join(f"{n} {v and round(v - 14, 1)} s" for n, v in back.items())
                   + f", wrong-person frames {wrong}")
        for looks in ("C", "D"):  # someone else returns (D = same shirt colour): must NOT be taken
            ev, log = reid_scenario(seed, looks, distractor_returns=True)
            wrong = sum(1 for r in log if r[0] >= 8 and (r[1] not in (None, 1) or r[2] not in (None, 1)))
            forgot = any(e["event"] == "forget" for e in ev)
            report(f"re-ID other person ({looks}) s{seed}", wrong == 0 and forgot,
                   f"wrong-person frames {wrong}, forgotten after memory {forgot}")
        # Manual pick of A while the sound points at B: sound must not take the lock away.
        ev, log = reid_scenario(seed, "A", beacon="B", select_at=1.0)
        held = all(r[1] == 1 and r[2] == 1 for r in log if 1.0 < r[0] < 8)
        back = first_time(log, 1, 3, 14)
        report(f"manual pick vs sound s{seed}", held and back is not None,
               f"held #1 while sound pointed at #2: {held}, re-ID to #3 at {back and round(back - 14, 1)} s")
        # Id swap when A and B cross: the lock must follow A's new id, not B, and the template must not learn B.
        for other in ("B", "D"):  # B: clearly different; D: same shirt colour (info only: too alike to call)
            rng = random.Random(100 + seed)
            f = fusion.Fusion({"sound_select": False})
            tgt_log = []
            for k in range(200):  # 40 s at 5 fps
                t = k * 0.2
                a_id, b_id = (1, 2) if t < 15 else (2, 1)  # tracker swaps the ids at 15 s
                tracks = [{"track_id": a_id, "bearing_deg": -5.0, "app": descriptor(rng, LOOKS["A"]), "clean": True},
                          {"track_id": b_id, "bearing_deg": 10.0, "app": descriptor(rng, LOOKS[other]), "clean": True}]
                out = f.add_frame(t, tracks, 1 if k == 1 else None)
                tgt_log.append((t, out["simple"]["target"], out["score"]["target"]))
            fixed = first_time([(t, s) for t, s, _ in tgt_log], 1, 2, 15)
            wrong = sum(1 for t, s, sc in tgt_log if t > 17 and (s != 2 or sc != 2))
            text = f"lock moved to A's new id after {fixed and round(fixed - 15, 1)} s, wrong frames after 17 s: {wrong}"
            if other == "B":
                report(f"crossing id swap (A/B) s{seed}", fixed is not None and fixed - 15 < 2.0 and wrong == 0, text)
            else:
                print(f"{'crossing id swap (A/D) s' + str(seed):34s} {text}   (info: known limit, colours too alike)")
        # Sound selection off: nobody is locked by sound.
        ev, log = reid_scenario(seed, "A", sound_select=False)
        never = all(r[1] is None and r[2] is None for r in log)
        report(f"sound select off s{seed}", never, f"no lock from sound: {never}")
    return failures


def main():
    failures = reid_checks()
    for mirror in (False, True):
        for seed in range(5):
            calib, events, log = scenario(seed, mirror)
            ok_cal = calib["ok"] and calib["mirror"] == mirror and abs(fusion.wrap180(calib["offset_deg"] - 40)) < 6  # cam = s*raw - offset, raw = s*(b + 40) -> offset 40 either way
            # After the handoff at 21 s, both strategies should end on track 1; before it, on track 2.
            res = {}
            for idx, name in ((1, "score"), (2, "simple")):
                t2 = first_time(log, idx, 2, 12)
                t1 = first_time(log, idx, 1, 21)
                end_target = log[-1][idx]
                wrong = sum(1 for row in log if 12 <= row[0] < 21 and row[idx] == 1) + \
                    sum(1 for row in log if row[0] >= 24 and row[idx] == 2)
                res[name] = (t2, t1, end_target, wrong)
            good = ok_cal and all(r[0] is not None and r[1] is not None and r[2] == 1 for r in res.values())
            failures += not good
            print(f"mirror={mirror!s:5} seed={seed} calib off={calib.get('offset_deg')} mirror={calib.get('mirror')} "
                  f"resid_med={calib.get('resid_med_deg')} pairs={calib['pairs']} | "
                  + " | ".join(f"{n}: lock#2 at {r[0] and round(r[0] - 12, 1)} s, #1 at {r[1] and round(r[1] - 21, 1)} s after handoff, "
                               f"end #{r[2]}, wrong-frames {r[3]}" for n, r in res.items())
                  + ("" if good else "   <-- FAIL"))
    print("PASS" if failures == 0 else f"FAIL ({failures} runs)")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())

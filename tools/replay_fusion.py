"""Replay a phone session log (cv-*.jsonl from the fusion screen) through the SAME fusion.py.

  python -I tools/replay_fusion.py <log.jsonl> [--tol 25] [--strategy simple] [--min-share 0.6] ...

1. Parity: with no overrides, the replayed output must equal what the phone logged
   (target / candidate / steering per frame, both strategies). Exit code 1 if not.
2. Summary for both strategies: first lock, switches, losses, fraction of frames locked,
   and a compact timeline (one character per 0.5 s: digit = locked track id mod 10,
   'c' = candidate only, '.' = searching, ' ' = no frame).
Overrides (--tol, ...) give a what-if run; parity is then skipped.
No ground truth is in the log: note who held the beacon when, and compare by eye.
"""
import argparse
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "python"))
import fusion  # noqa: E402

COMPARE = [("target",), ("candidate",), ("steer_src",), ("score", "target"), ("simple", "target")]


def get(d, path):
    for k in path:
        d = d.get(k) if isinstance(d, dict) else None
    return d


def reclean(tr, tracks, w=640.0):
    """Same rule as Appearance.isClean() since 0.3-1124-17xx: not cut at the LEFT/RIGHT edge (2 % margin)
    and < 15 % covered by another box. Top/bottom cuts are fine (ground-level camera cuts feet/heads).
    Uses tracked boxes only (the phone also checks untracked detections)."""
    x1, y1, x2, y2 = tr["bbox"]
    if x1 < 0.02 * w or x2 > 0.98 * w:
        return False
    area = max((x2 - x1) * (y2 - y1), 1e-6)
    for o in tracks:
        if o is tr:
            continue
        a1, b1, a2, b2 = o["bbox"]
        iw, ih = min(x2, a2) - max(x1, a1), min(y2, b2) - max(y1, b1)
        if iw > 0 and ih > 0 and iw * ih > 0.15 * area:
            return False
    return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("log")
    ap.add_argument("--tol", type=float)
    ap.add_argument("--strategy", choices=["score", "simple"])
    ap.add_argument("--min-share", type=float)
    ap.add_argument("--min-valid", type=int)
    ap.add_argument("--hold", type=float)
    ap.add_argument("--reid-sim", type=float, help="what-if re-ID similarity threshold")
    ap.add_argument("--no-reid", action="store_true")
    ap.add_argument("--reclean", action="store_true",
                    help="recompute 'clean' with the 0.3-1124-17xx+ rule (only left/right edges + occlusion)")
    args = ap.parse_args()
    overrides = {k: v for k, v in {"tol_deg": args.tol, "strategy": args.strategy, "score_min_share": args.min_share,
                                   "score_min_valid": args.min_valid, "simple_hold_s": args.hold,
                                   "reid_min_sim": args.reid_sim, "reid": False if args.no_reid else None}.items()
                 if v is not None}

    lines = [json.loads(l) for l in open(args.log, encoding="utf-8") if l.strip()]
    header = lines[0]
    cfg = dict(header.get("fusion_config", {}))
    f = fusion.Fusion(cfg)
    cal = header.get("calibration", {})
    if cal.get("ok"):
        f.set_calibration(cal["offset_deg"], cal["mirror"])
    restored = bool(header.get("fusion_state"))
    if restored:   # logs from 0.3-1124-18xx+: state at the moment recording started
        f.restore(header["fusion_state"])
    if overrides:
        f.set_config(overrides)

    tracks = []
    rows = []          # (t, replay_out, phone_out)
    events = []
    mismatches = []
    n_doa = n_valid = 0
    warm = not restored
    skipped_warm = 0
    pending_select = None
    for rec in lines[1:]:
        typ = rec.get("type")
        if typ == "frame":
            tracks = rec["tracks"]
            if args.reclean:
                tracks = [dict(tr, clean=reclean(tr, tracks)) for tr in tracks]
        elif typ == "doa":
            n_doa += 1
            n_valid += bool(rec["valid"])
            f.add_doa(rec["t_ns"] / 1e9, rec["valid"], rec["angle_deg"], rec["confidence"])
        elif typ == "config":
            f.set_config(rec["config"])
            if overrides:
                f.set_config(overrides)
        elif typ == "calib":
            if rec["action"] == "start":
                f.calib_start(rec["t"])
            else:
                res = f.calib_finish(rec["t"])
                phone = rec.get("result", {})
                print(f"calibration at {rec['t']:.1f}: replay {res} | phone ok={phone.get('ok')} "
                      f"offset={phone.get('offset_deg')} mirror={phone.get('mirror')}")
        elif typ == "select":   # "pick the person on the centre line" (pinned lock), applied with the next frame
            pending_select = rec.get("track_id")
        elif typ == "fusion":
            out = f.add_frame(rec["t"], tracks, pending_select)
            pending_select = None
            events += out["events"]
            rows.append((rec["t"], out, rec))
            # The phone's fusion keeps running before "record" is pressed, so it may start the log with
            # a lock the replay cannot know about. Compare only once the phone has been fully unlocked.
            if warm and all(get(rec, p) is None for p in (("target",), ("score", "target"), ("simple", "target"))):
                warm = False
            if warm:
                skipped_warm += 1
            elif not overrides:
                for path in COMPARE:
                    a, b = get(out, path), get(rec, path)
                    if a != b:
                        mismatches.append((rec["t"], ".".join(path), a, b))
                sa, sb = out.get("steer_deg"), rec.get("steer_deg")
                if (sa is None) != (sb is None) or (sa is not None and abs(sa - sb) > 0.05):
                    mismatches.append((rec["t"], "steer_deg", sa, sb))

    if not rows:
        print("no fusion records in this log (was it recorded on the fusion screen, version >= 0.3?)")
        return 1
    t0 = rows[0][0]
    span = rows[-1][0] - t0
    print(f"{os.path.basename(args.log)}: {len(rows)} frames over {span:.1f} s, DOA {n_doa} ({n_valid} valid)"
          f", calibration {'offset %.1f mirror %s' % (cal.get('offset_deg'), cal.get('mirror')) if cal.get('ok') else 'none at start'}")
    print("config:", json.dumps(f.cfg, sort_keys=True))
    if overrides:
        print("what-if overrides:", overrides, "(parity check skipped)")
    else:
        print(f"parity phone vs laptop: {'OK' if not mismatches else '%d mismatches' % len(mismatches)}"
              + (f" (first {skipped_warm} frames skipped: phone still held a lock from before recording)" if skipped_warm else ""))
        for m in mismatches[:10]:
            print("   t=%.2f %s replay=%r phone=%r" % m)

    for name in ("score", "simple"):
        locked = sum(1 for _, o, _ in rows if o[name]["target"] is not None)
        ev = [e for e in events if e["strategy"] == name]
        first = next((e["t"] - t0 for e in ev if e["event"] == "lock"), None)
        print(f"\n[{name}] locked {locked / len(rows):.0%} of frames; first lock "
              f"{'never' if first is None else '%.1f s' % first}; "
              f"locks {sum(e['event'] == 'lock' for e in ev)}, switches {sum(e['event'] == 'switch' for e in ev)}, "
              f"losses {sum(e['event'] == 'lost' for e in ev)}, manual {sum(e['event'] == 'manual' for e in ev)}, re-ID {sum(e['event'] == 'reid' for e in ev)}, "
              f"forgotten {sum(e['event'] == 'forget' for e in ev)}")
        for e in ev:
            print(f"   {e['t'] - t0:6.1f} s  {e['event']:6s} {e.get('from')} -> {e.get('to', '')}  {e.get('why', '')}")
        line = []
        k = 0
        for b in range(int(span / 0.5) + 1):
            tb = t0 + 0.5 * (b + 1)
            sym = " "
            while k < len(rows) and rows[k][0] < tb:
                o = rows[k][1][name]
                sym = (str(o["target"] % 10) if o["target"] is not None else
                       "r" if o.get("state") == "recovering" else ("c" if o["candidate"] is not None else "."))
                k += 1
            line.append(sym)
        print("   timeline (0.5 s/char, r = recovering by appearance): " + "".join(line))
    return 1 if mismatches else 0


if __name__ == "__main__":
    sys.exit(main())

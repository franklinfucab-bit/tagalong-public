"""Stage 1 check: replay a phone-recorded trial through the DESKTOP RX4 and compare.

Same raw audio, same health dicts, same received_at times, fresh estimator on both
sides. If the phone port is faithful, every window gives the same valid/reason and
the same angles (small float differences across numpy/BLAS builds are reported).
This is an identical-input consistency check, not a physical accuracy measurement.

Usage (on the PC, in the ee475-acoustic-localization checkout's .venv):
    python tools/compare_phone_trial.py <trial folder or trial.json> --app <repo>/SEN0325-Pico-Setup
"""
from pathlib import Path
from collections import Counter
import argparse, hashlib, json, sys, tempfile

import numpy as np

KEYS = ('raw_angle_deg', 'angle_deg', 'confidence')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('trial', type=Path)
    parser.add_argument('--app', type=Path, required=True, help='path to SEN0325-Pico-Setup')
    # ARM (phone) and x86 (PC) numpy builds differ in the last float bits.
    parser.add_argument('--tolerance', type=float, default=0.01)
    args = parser.parse_args()

    path = args.trial / 'trial.json' if args.trial.is_dir() else args.trial
    trial = json.loads(path.read_text(encoding='utf-8-sig'))
    raw_path = path.with_name(trial['raw_file'])
    if hashlib.sha256(raw_path.read_bytes()).hexdigest() != trial['raw_sha256']:
        raise SystemExit('raw_sha256 mismatch: file changed after recording')
    sys.path.insert(0, str(args.app.resolve()))
    from beacon_dsp import BeaconEstimator

    with np.load(raw_path, allow_pickle=False) as z:
        audio = z['audio'].copy()
        times = z['received_at'].copy()
    with tempfile.TemporaryDirectory() as folder:
        geometry = Path(folder) / 'geometry.json'
        geometry.write_text(json.dumps(trial['geometry']))
        desktop = BeaconEstimator(geometry, trial['profile'])
        rows = []
        for sample, now, event in zip(audio, times, trial['events']):
            pc, _ = desktop.estimate(sample, event['health'], float(now))
            rows.append((event, event['estimate'], pc))

    status_mismatch = []
    max_diff = {k: 0.0 for k in KEYS}
    for event, phone, pc in rows:
        if phone.get('valid') != pc.get('valid') or phone.get('reason') != pc.get('reason'):
            status_mismatch.append({'sequence': event['sequence'], 'phone': phone.get('reason'), 'pc': pc.get('reason')})
            continue
        if pc.get('valid'):
            for k in KEYS:
                diff = abs(float(phone[k]) - float(pc[k]))
                if k != 'confidence':
                    diff = abs((diff + 180) % 360 - 180)
                max_diff[k] = max(max_diff[k], diff)

    report = {
        'trial': str(path), 'receiver': trial.get('receiver'), 'profile': trial['profile'],
        'windows': len(rows), 'raw_sha256_verified': True,
        'phone_reasons': dict(Counter(r[1].get('reason') for r in rows)),
        'pc_reasons': dict(Counter(r[2].get('reason') for r in rows)),
        'phone_valid': sum(bool(r[1].get('valid')) for r in rows),
        'pc_valid': sum(bool(r[2].get('valid')) for r in rows),
        'status_mismatches': status_mismatch,
        'max_abs_difference': max_diff,
        'passed': not status_mismatch and all(v <= args.tolerance for v in max_diff.values()),
        'limitation': 'Identical recorded input only. Says nothing about physical bearing accuracy.',
    }
    out = path.with_name('phone-vs-pc-replay.json')
    out.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps({k: v for k, v in report.items() if k != 'status_mismatches'}, indent=2, ensure_ascii=False))
    print('status mismatches:', len(status_mismatch), '->', out)
    raise SystemExit(0 if report['passed'] else 1)


if __name__ == '__main__':
    main()

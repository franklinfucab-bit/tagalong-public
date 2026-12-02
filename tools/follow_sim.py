"""Follow-controller sanity sim: differential-drive cart, person walking a curve at 0.8-1.0 m/s.
Vision every 1/6 s with 0.30 s latency, bearing noise 2 deg, distance noise 10 %. Drive loop 20 Hz."""
import math, random

def run(kw, kv, seed=0, latency=0.30, fps=6.0, vmax=1.3, wmax=1.2, comp=True, T=60.0, ff=True, brake=True):
    rng = random.Random(seed)
    dt = 0.05
    rx = ry = rth = 0.0
    px, py_ = 2.0, 0.0
    v = w = 0.0
    obs = []          # (t_available, bearing, dist)
    last_vis = None; t_next = 0.0; d_f = None; dd = 0.0; t_prev = None; used = None
    errs = []; flips = 0; last_sign = 0; wlog = []
    t = 0.0
    while t < T:
        # person: walk, gentle curves, a stop at 20-25 s
        sp = 0.0 if 20 < t < 25 else 0.9
        hd = 0.35 * math.sin(t / 6.0)
        px += sp * math.cos(hd) * dt; py_ += sp * math.sin(hd) * dt
        # camera frame
        if t >= t_next:
            t_next += 1 / fps
            dx, dy = px - rx, py_ - ry
            b = math.atan2(dy, dx) - rth
            b = (b + math.pi) % (2 * math.pi) - math.pi
            d = math.hypot(dx, dy)
            obs.append((t + latency, -b + rng.gauss(0, math.radians(2)), d * (1 + rng.gauss(0, 0.10))))  # bearing + = right
        while obs and obs[0][0] <= t:
            last_vis = obs.pop(0)
        if last_vis:
            _, b, d = last_vis
            if comp:
                b = b + w * latency  # rotation since the frame (w + = left moves the person right in the image)
            bd = math.degrees(b)
            w_cmd = 0.0 if abs(bd) < 3 else -kw * b
            if used is not last_vis:   # new frame: filtered distance and its rate -> person's speed
                tv = last_vis[0]
                if d_f is None: d_f = d
                else:
                    d_new = 0.6 * d_f + 0.4 * d
                    if t_prev is not None and tv > t_prev: dd = 0.7 * dd + 0.3 * (d_new - d_f) / (tv - t_prev)
                    d_f = d_new
                t_prev = tv; used = last_vis
            v_person = max(0.0, v + dd) if ff else 0.0
            e = d_f - 2.0
            v_cmd = v_person + (kv * e if abs(e) > 0.2 else 0.0)
            v_cmd *= max(0.0, 1 - abs(bd) / 30)
            if brake:  # never faster than we can stop from before reaching 1.2 m (with latency)
                room = max(0.0, d_f - 1.2 - v * latency)
                v_cmd = min(v_cmd, math.sqrt(2 * 1.0 * room))
            v_cmd = max(-0.1, min(vmax, v_cmd)); w_cmd = max(-wmax, min(wmax, w_cmd))
            v += max(-1.0 * dt, min(0.5 * dt, v_cmd - v))       # accel 0.5, brake 1.0 m/s^2
            w += max(-2.0 * dt, min(2.0 * dt, w_cmd - w))
        rx += v * math.cos(rth) * dt; ry += v * math.sin(rth) * dt; rth += w * dt
        t += dt
        if t > 10:
            errs.append(math.hypot(px - rx, py_ - ry) - 2.0)
            s = (w > 0.05) - (w < -0.05)
            if s and s != last_sign: flips += 1; last_sign = s
    errs.sort()
    return errs[len(errs) // 2], errs[int(0.05 * len(errs))], errs[int(0.95 * len(errs))], flips

print("kw   kv   ff    | dist err median  p5    p95  | w sign flips (oscillation)")
print("(ff column = braking limit on/off; feedforward always on)")
for kw in (1.0, 1.5, 2.5):
    for kv in (0.5, 0.8):
        for comp in (True, False):
            r = [run(kw, kv, s, brake=comp) for s in range(5)]
            med = sum(x[0] for x in r) / 5; p5 = min(x[1] for x in r); p95 = max(x[2] for x in r); fl = sum(x[3] for x in r) / 5
            print(f"{kw:3.1f}  {kv:3.1f}  {str(comp):5s} |   {med:+.2f}  {p5:+.2f}  {p95:+.2f} m | {fl:5.1f}")
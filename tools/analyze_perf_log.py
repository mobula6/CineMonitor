#!/usr/bin/env python3
"""Analyze CineMonitor [PERF]/[DIAG] logs split by [DIAG_PHASE] markers.

Usage:
  python3 tools/analyze_perf_log.py /path/to/cinemonitor_perf.log [--events]

This script is intentionally standard-library only so it can be reused on the Mac
side without modifying the iOS 10 app bundle.
"""
import re
import sys
from collections import OrderedDict

NUM = r"[-+]?\d+(?:\.\d+)?"

PERF_PATTERNS = {
    "state": rf"state=(\d+)",
    "fps": rf"\bfps=(\d+)",
    "stats_fps": rf"stats_fps=({NUM})",
    "res": r"res=(\d+x\d+)",
    "push_ms": rf"push_ms=({NUM})",
    "bitrate": rf"bitrate=({NUM})",
    "rss": rf"rss=({NUM})",
    "cpu": rf"cpu=({NUM})",
    "udp": r"udp=(\d+)",
    "srtpOk": r"srtpOk=(\d+)",
    "srtpFail": r"srtpFail=(\d+)",
    "vRtp": r"vRtp=(\d+)",
    "gaps": r"gaps=(\d+)",
    "reord": r"reord=(\d+)",
    "dup": r"dup=(\d+)",
    "wrap": r"wrap=(\d+)",
    "auOk": r"au\(ok=(\d+)",
    "auInc": r"inc=(\d+)",
    "auIrap": r"irap=(\d+)",
    "auBp": r"bp=(\d+)",
    "decSent": r"dec\(sent=(\d+)",
    "decOut": r"out=(\d+)",
    "decCorrupt": r"corrupt=(\d+)",
    "decAvg": rf"avg=({NUM})",
    "decP95": rf"p95=({NUM})",
    "decMax": rf"max=({NUM})",
    "q": r"q=(\d+)",
    "pli": r"recov\(pli=(\d+)",
    "recAvg": rf"recov\(pli=\d+ avg=({NUM})",
    "recMax": rf"recov\(pli=\d+ avg={NUM} max=({NUM})",
    "audRx": r"aud\(rx=(\d+)",
}

DIAG_PATTERNS = {
    "hud_calls": r"hud\(calls=(\d+)",
    "hud_avg_ms": rf"hud\(calls=\d+ avg_ms=({NUM})",
    "hud_max_ms": rf"hud\(calls=\d+ avg_ms={NUM} max_ms=({NUM})",
    "main_lag_max_ms": rf"main_lag_max_ms=({NUM})",
    "dc_total": r"dc\(total=(\d+)",
    "dc_read": r"read=(\d+)",
    "dc_chg": r"chg=(\d+)",
    "rec_state_msgs": r"recState=(\d+)",
    "rec_fmt_msgs": r"recFmt=(\d+)",
    "other_prop_msgs": r"other=(\d+)",
    "frames_drop_evt": r"framesDropEvt=(\d+)",
    "last_frames_drop": r"lastFramesDrop=(\d+)",
    "sdp_req": r"sdpReq=(\d+)",
    "ssrc_chg": r"ssrcChg=(\d+)",
    "pt_chg": r"ptChg=(\d+)",
    "seq_reset": r"seqReset=(\d+)",
    "srtp_fail": r"srtpFail=(\d+)",
    "replay_old": r"replayOld=(\d+)",
    "sdp_reneg": r"sdpReneg=(\d+)",
    "dec_reset": r"decReset=(\d+)",
    "diag_bp": r"\bbp=(\d+)",
    "eng_pli": r"engPli=(\d+)",
    "res_chg": r"resChg=(\d+)",
    "mq_samples": r"mq\(samples=(\d+)",
    "mq_avg_ms": rf"mq\(samples=\d+ avg_ms=({NUM})",
    "mq_max_ms": rf"mq\(samples=\d+ avg_ms={NUM} max_ms=({NUM})",
    "au_cnt": r"au\(cnt=(\d+)",
    "au_avg_bytes": rf"au\(cnt=\d+ avgB=({NUM})",
    "au_max_bytes": r"maxB=(\d+)",
    "max_pending": r"maxPending=(\d+)",
    "last_drop_pending": r"lastDropPending=(\d+)",
    "last_drop_bytes": r"lastDropB=(\d+)",
}

INT_KEYS = set(PERF_PATTERNS) | set(DIAG_PATTERNS)
FLOAT_KEYS = {"stats_fps", "push_ms", "bitrate", "rss", "cpu", "decAvg", "decP95", "decMax",
              "recAvg", "recMax", "hud_avg_ms", "hud_max_ms", "main_lag_max_ms",
              "mq_avg_ms", "mq_max_ms", "au_avg_bytes"}


def parse_line(line, patterns, prefix):
    d = {}
    for k, pat in patterns.items():
        m = re.search(pat, line)
        if not m:
            continue
        v = m.group(1)
        try:
            if k in FLOAT_KEYS or "." in v:
                d[k] = float(v)
            else:
                d[k] = int(v)
        except ValueError:
            pass
    return d


def percentile(vals, p):
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = (len(s) - 1) * p / 100.0
    lo = int(idx)
    hi = min(lo + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (idx - lo)


def median(vals):
    return percentile(vals, 50)


def longest_run(vals, pred):
    best = cur = 0
    for v in vals:
        if pred(v):
            cur += 1
            best = max(best, cur)
        else:
            cur = 0
    return best


def delta(a, b, key):
    if key not in a or key not in b:
        return 0
    return b[key] - a[key]


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    path = sys.argv[1]
    show_events = "--events" in sys.argv

    lines = open(path, errors="replace").read().splitlines()
    phases = []  # (name, phase_line_idx)
    events = []
    for i, line in enumerate(lines):
        if line.startswith("[DIAG_PHASE]"):
            m = re.search(r"\]\s*(\S+)", line)
            phases.append((m.group(1) if m else line.strip(), i))
        elif line.startswith("[DIAG_EVT]") or line.startswith("[DIAG_ABORT]") or line.startswith("[DIAG_SAFETY_STOP]"):
            events.append((i, line))

    if not phases:
        print("No [DIAG_PHASE] markers found; falling back to whole-log summary.")
        phases = [("whole", 0)]

    bounds = []
    for idx, (name, line_i) in enumerate(phases):
        end = phases[idx + 1][1] if idx + 1 < len(phases) else len(lines)
        bounds.append((name, line_i, end))

    print(f"Log: {path}")
    print(f"Lines: {len(lines)}, phases: {[p[0] for p in phases]}")
    print()

    for name, start, end in bounds:
        perf = []
        diag = []
        for line in lines[start:end]:
            if line.startswith("[PERF]"):
                perf.append(parse_line(line, PERF_PATTERNS, "PERF"))
            elif line.startswith("[DIAG]"):
                diag.append(parse_line(line, DIAG_PATTERNS, "DIAG"))

        print(f"=== Phase: {name} (perf={len(perf)}, diag={len(diag)}) ===")
        if perf:
            fps = [d.get("fps", 0) for d in perf]
            stats_fps = [d.get("stats_fps", 0.0) for d in perf]
            print(f"  fps: mean={sum(fps)/len(fps):.2f} median={median(fps):.1f} "
                  f"min={min(fps)} p5={percentile(fps,5):.1f} p95={percentile(fps,95):.1f} "
                  f"<20={sum(1 for v in fps if v < 20)} <10={sum(1 for v in fps if v < 10)} "
                  f"longest<10={longest_run(fps, lambda v: v < 10)}s")
            print(f"  stats_fps: mean={sum(stats_fps)/len(stats_fps):.2f}")
            for k in ("bitrate", "cpu", "rss", "push_ms", "decAvg", "decP95", "decMax"):
                vals = [d.get(k, 0.0) for d in perf]
                print(f"  {k}: mean={sum(vals)/len(vals):.2f} max={max(vals):.2f}")
            first, last = perf[0], perf[-1]
            delta_bits = []
            for k in ("udp", "srtpOk", "srtpFail", "vRtp", "gaps", "reord", "dup", "wrap",
                      "auOk", "auInc", "auIrap", "auBp", "decSent", "decOut", "decCorrupt",
                      "pli", "audRx"):
                d = delta(first, last, k)
                if d:
                    delta_bits.append(f"{k}+={d}")
            if delta_bits:
                print("  cumulative deltas: " + " ".join(delta_bits))
            res = last.get("res", "?")
            print(f"  last: res={res} q={last.get('q')} state={last.get('state')} "
                  f"recMax={last.get('recMax')} avgDec={last.get('decAvg')}")
        if diag:
            sums = {}
            maxs = {}
            for k in diag[0]:
                vals = [d[k] for d in diag if k in d]
                if not vals:
                    continue
                if k in ("hud_avg_ms", "hud_max_ms", "main_lag_max_ms", "mq_avg_ms", "mq_max_ms"):
                    maxs[k] = max(vals)
                    sums[k] = sum(vals) / len(vals)
                elif k in ("max_pending", "max_pending", "au_max_bytes", "hud_calls",
                           "dc_total", "rec_state_msgs", "rec_fmt_msgs", "other_prop_msgs"):
                    sums[k] = sum(vals)
                    maxs[k] = max(vals)
                else:
                    sums[k] = sum(vals)
                    maxs[k] = max(vals)
            def s(k):
                return sums.get(k, 0)
            print(f"  hud: calls={int(s('hud_calls'))} avg={s('hud_avg_ms'):.2f}ms max={maxs.get('hud_max_ms',0):.2f}ms "
                  f"main_lag_max={maxs.get('main_lag_max_ms',0):.2f}ms")
            print(f"  dc: total={int(s('dc_total'))} read={int(s('dc_read'))} chg={int(s('dc_chg'))} "
                  f"recState={int(s('rec_state_msgs'))} recFmt={int(s('rec_fmt_msgs'))} other={int(s('other_prop_msgs'))} "
                  f"framesDropEvt={int(s('frames_drop_evt'))} lastFramesDrop={int(maxs.get('last_frames_drop',0))} sdpReq={int(s('sdp_req'))}")
            print(f"  stream: ssrcChg={int(s('ssrc_chg'))} ptChg={int(s('pt_chg'))} seqReset={int(s('seq_reset'))} "
                  f"srtpFail={int(s('srtp_fail'))} replayOld={int(s('replay_old'))} sdpReneg={int(s('sdp_reneg'))} "
                  f"decReset={int(s('dec_reset'))} bp={int(s('diag_bp'))} engPli={int(s('eng_pli'))} resChg={int(s('res_chg'))}")
            print(f"  mediaQueue: samples={int(s('mq_samples'))} avg={s('mq_avg_ms'):.2f}ms max={maxs.get('mq_max_ms',0):.2f}ms")
            print(f"  AU: cnt={int(s('au_cnt'))} avgB={s('au_avg_bytes'):.0f} maxB={int(maxs.get('au_max_bytes',0))} "
                  f"maxPending={int(maxs.get('max_pending',0))} lastDropPending={int(maxs.get('last_drop_pending',0))} "
                  f"lastDropB={int(maxs.get('last_drop_bytes',0))}")
        print()

    if show_events or events:
        print("=== Events ===")
        for i, line in events:
            print(f"{i}: {line}")
        print()

    # Simple verdict hints
    print("=== Hints ===")
    print("  H1 HUD storm: hud calls/s or main_lag_max high while decode/queue healthy")
    print("  H2 backpressure: diag_bp/engPli/recov rise, maxPending near 4, dec healthy")
    print("  H3 stream reset: ssrcChg/ptChg/seqReset/replayOld/sdpReneg/decReset/resChg > 0 around rec_start")
    print("  H4 receive queue: mq_latency high or gaps/reord rise while bitrate/vRtp rises")
    print("  H5 camera source: fps falls while vRtp/bitrate falls and gaps/bp/dec healthy")
    return 0


if __name__ == "__main__":
    sys.exit(main())

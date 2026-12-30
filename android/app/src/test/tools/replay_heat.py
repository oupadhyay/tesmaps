#!/usr/bin/env python3
"""Replays frame rate limits over the thermal timelines in car logs: how many minutes would they have taken away?

  replay_heat.py LOG.jsonl ...

The logs before 0.5.0 have the thermal level but no headroom, so the forecast of HeatRule cannot be replayed. Instead:
  level2   limit whenever the level is 2 or more (the simplest rule)
  oracle   limit from 3 minutes before each start of level 3, which is the best that any forecast can do
  react    limit only from level 3 on. All three let go after 3 minutes below level 2.
"fast" is a sample of 5 s with 50 or more frames per second from Android Auto.
"""
import json, os, sys

COOL_MS = AHEAD_MS = 180_000


def samples(path):
    out = []
    for line in open(path, encoding='utf-8'):
        try: x = json.loads(line)
        except ValueError: continue
        if x.get('kind') == 'sample' and 'thermalStatus' in x: out.append((x['tsMs'], x['thermalStatus'], x['videoEncodedFps'], x['clientConnected']))
    return out


def limited(s, starts):
    """One flag per sample. [starts] says for each sample whether the limit begins or goes on there."""
    on, cool, flags = False, None, []
    for (t, level, _, _), hot in zip(s, starts):
        if hot: on, cool = True, None
        elif on and level < 2:
            cool = t if cool is None else cool
            if t - cool >= COOL_MS: on = False
        else: cool = None
        flags.append(on)
    return flags


for path in sys.argv[1:]:
    s = samples(path)
    if len(s) < 100: continue
    enter3 = [b[0] for a, b in zip(s, s[1:]) if a[1] < 3 <= b[1]]
    rules = {
        'level2': [x[1] >= 2 for x in s],
        'oracle': [x[1] >= 3 or any(0 <= e - x[0] <= AHEAD_MS for e in enter3) for x in s],
        'react': [x[1] >= 3 for x in s],
    }
    minutes = lambda keep: sum(k and x[3] for k, x in zip(keep, s)) * 5 / 60
    print(f"{os.path.basename(path)}: connected {minutes([True] * len(s)):.0f} min, level 3 for {minutes(rules['react']):.1f}, "
          f"started {len(enter3)} times, fast {minutes([x[2] >= 50 for x in s]):.1f}")
    for name, starts in rules.items():
        f = limited(s, starts)
        print(f"  {name}: limited {minutes(f):5.1f} min, of them fast before {minutes([a and x[2] >= 50 for a, x in zip(f, s)]):5.1f}, "
              f"Android Auto already at 31 or less {minutes([a and x[2] <= 31 for a, x in zip(f, s)]):5.1f}")

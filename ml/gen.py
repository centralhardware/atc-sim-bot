"""Synthetic training data for the ATC command parser.

Every sample is a list of (token, BIO-tag) pairs plus a set of intents. Fixes, runways and airlines are read
from src/main/resources/airports/WMKK/airspace.json, so the model never sees a hard-coded list of them.
"""
import json, random, re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RES = next(p for p in (ROOT / "server/src/main/resources", ROOT / "src/main/resources") if (p / "airports/WMKK/airspace.json").exists())
AIR = json.loads((RES / "airports/WMKK/airspace.json").read_text())
FIXES = [f["name"] for f in AIR["fixes"]]
RUNWAYS = [r["id"] for r in AIR["runways"]]
AIRLINES = AIR["airlines"]
STARS = [x["name"] for x in AIR.get("stars", [])]

INTENTS = ["heading", "altitude", "flight_level", "speed", "direct", "resume_star", "ils", "go_around",
           "handoff", "hold", "maintain", "expedite", "say_again", "none",
           "report_level", "report_heading", "report_speed", "report_position", "report_intentions",
           "report_established", "report_star", "expect_approach",
           "deviation_approved", "deviation_unable", "orbit", "orbit_until_advised"]
SLOTS = ["CALLSIGN", "LEFT", "RIGHT", "HDG", "ALT", "FL", "SPD", "FIX", "RWY", "DEG", "RATE", "ORBITS"]
TAGS = ["O"] + [f"{p}-{s}" for s in SLOTS for p in "BI"]

SPOKEN = {"0": ["zero"], "1": ["one", "wun"], "2": ["two", "too"], "3": ["three", "tree"], "4": ["four", "fower"],
          "5": ["five", "fife"], "6": ["six"], "7": ["seven"], "8": ["eight", "ait"], "9": ["nine", "niner"]}
ALPHA = dict(a="alfa", b="bravo", c="charlie", d="delta", e="echo", f="foxtrot", g="golf", h="hotel", i="india",
             j="juliett", k="kilo", l="lima", m="mike", n="november", o="oscar", p="papa", q="quebec", r="romeo",
             s="sierra", t="tango", u="uniform", v="victor", w="whiskey", x="xray", y="yankee", z="zulu")
R = random.Random()
P = lambda p: R.random() < p


def tokenize(s):  # must match Nlu.kt
    return [t for t in re.split(r"[^a-z0-9]+", s.lower()) if t]


def typo(w):
    if len(w) < 4 or not w.isalpha() or not P(0.07):
        return w
    i = R.randrange(len(w) - 1)
    op = R.randrange(4)
    if op == 0: return w[:i] + w[i + 1:]
    if op == 1: return w[:i] + w[i + 1] + w[i] + w[i + 2:]
    if op == 2: return w[:i] + w[i] + w[i:]
    return w[:i] + R.choice("abcdefghijklmnopqrstuvwxyz") + w[i + 1:]


def perturb(w, k=None):
    """1-2 random character edits (drop, swap, double, substitute, vowel swap): 'descend' -> 'decend', 'dscend'."""
    for _ in range(k or R.choice([1, 1, 2])):
        if len(w) < 3: break
        i = R.randrange(len(w) - 1); op = R.randrange(5)
        if op == 0: w = w[:i] + w[i + 1:]
        elif op == 1: w = w[:i] + w[i + 1] + w[i] + w[i + 2:]
        elif op == 2: w = w[:i] + w[i] + w[i:]
        elif op == 3: w = w[:i] + R.choice("abcdefghijklmnopqrstuvwxyz") + w[i + 1:]
        else:
            vs = [j for j, c in enumerate(w) if c in "aeiouy"]
            if vs: j = R.choice(vs); w = w[:j] + R.choice("aeiouy") + w[j + 1:]
    return w


SHORT = {"descend": ["desc", "des", "dsc", "dsnd"], "climb": ["clb", "clm", "clmb"]}
COMMON = {"descend": ["decent", "desend", "decend", "dscend", "descent", "desent"], "climb": ["clime", "climbe", "clim", "climp"]}


def verb(v):
    """'descend'/'climb' as typed in a hurry: often edit-perturbed, abbreviated or a common misspelling."""
    r = R.random()
    if r < 0.55: return v
    if r < 0.82: return perturb(v)
    if r < 0.91: return R.choice(SHORT[v])
    return R.choice(COMMON[v])


def spoken(digits):
    return [R.choice(SPOKEN[d]) if P(0.8) else SPOKEN[d][0] for d in digits]


class S:
    def __init__(self):
        self.toks, self.intents = [], set()

    def o(self, text):
        for w in text.split():
            self.toks.append((typo(w), "O"))
        return self

    def slot(self, words, label):
        for i, w in enumerate(words):
            self.toks.append((w, ("B-" if i == 0 else "I-") + label))
        return self


def num_words(n, style):
    """Number words for headings / speeds / FL: digit by digit (ICAO) or plain."""
    d = str(n)
    if style == "spoken": return spoken(d)
    return [d]


def altitude_words(ft, style):
    th, hu = divmod(ft, 1000)
    hu //= 100
    if style == "spoken":
        w = spoken(str(th)) + ["thousand"]
        if hu: w += [R.choice(SPOKEN[str(hu)])] + ["hundred"]
        return w + (["feet"] if P(0.5) else [])
    if style == "k": return [f"{ft / 1000:g}k"] if P(0.7) else [f"{ft / 1000:g}", "k"]
    if style == "words":
        names = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen".split()
        if th < len(names):
            return [names[th], "thousand"] + ([names[hu], "hundred"] if hu else []) + (["feet"] if P(0.4) else [])
    return [str(ft)] + (["ft"] if P(0.3) else ["feet"] if P(0.3) else [])


def callsign(s):
    a = R.choice(AIRLINES)
    n = str(R.randint(1, 2999))
    r = R.random()
    if r < 0.45: s.slot(a["telephony"].lower().split() + spoken(n), "CALLSIGN")
    elif r < 0.65: s.slot(a["telephony"].lower().split() + [n], "CALLSIGN")
    elif r < 0.9: s.slot([a["icao"].lower() + n], "CALLSIGN")
    else: s.slot([a["icao"].lower(), n], "CALLSIGN")


def style(sloppy):
    return R.choice(["digits", "digits"]) if sloppy else R.choice(["spoken", "spoken", "spoken", "digits"])


# ---- clause generators: each appends tokens and intents ----
def c_heading(s, sloppy):
    hdg = R.randrange(10, 361, 5) if P(0.8) else R.randint(1, 360)
    d3 = f"{hdg:03d}"
    s.intents.add("heading")
    dirn = R.choice([None, "LEFT", "RIGHT"])
    if sloppy and P(0.35):
        pre = {None: "h", "LEFT": "l", "RIGHT": "r"}[dirn]
        s.slot([pre + d3 if P(0.8) else pre + str(hdg)], "HDG"); return
    if dirn:
        if sloppy and P(0.5): s.slot([typo(dirn.lower())], dirn)
        else: s.o(R.choice(["turn", "turn", "fly"])).slot([dirn.lower()], dirn)
        if P(0.85) or not sloppy: s.o(R.choice(["heading", "heading", "hdg"]) if sloppy else "heading")
    else:
        s.o(R.choice(["fly heading", "heading", "hdg", "turn heading", "steer"]) if sloppy else R.choice(["fly heading", "heading", "turn heading"]))
    st = style(sloppy)
    s.slot(spoken(d3) if st == "spoken" else [d3 if P(0.7) else str(hdg)], "HDG")
    if P(0.15): s.o("degrees")


def c_altitude(s, sloppy):
    ft = R.randrange(2000, 15001, 500 if P(0.4) else 1000)
    s.intents.add("altitude")
    vb = verb(R.choice(["descend", "climb"]))
    if sloppy:
        if P(0.25):
            s.slot(["a" + str(ft // 100)], "ALT"); return
        v = R.choice(["V", "V", "V", "V to", "down", "up", "", "alt", "altitude"])
        if v: s.o(v.replace("V", verb(R.choice(["descend", "climb"]))))
        s.slot(altitude_words(ft, R.choice(["k", "digits", "digits", "words"])), "ALT")
        return
    if P(0.7):
        s.o(vb + R.choice([" and maintain", " and maintain", " to", ""]))
        if P(0.1): s.o("altitude")
        s.intents.add("maintain") if False else None
    else:
        s.o(R.choice(["maintain", "maintain altitude"])); s.intents.add("maintain")
    s.slot(altitude_words(ft, R.choice(["spoken", "spoken", "digits", "words"])), "ALT")


def c_fl(s, sloppy):
    fl = R.randrange(60, 300, 10 if P(0.7) else 5)
    s.intents.add("flight_level")
    if sloppy:
        if P(0.4): s.slot(["fl" + str(fl)], "FL"); return
        v = R.choice(["descend", "climb", "descend", "climb", "down", "up", ""])
        if v in SHORT: v = verb(v)
        if v: s.o(v + (" to" if P(0.15) else ""))
        # a bare 3-digit number after a climb/descend verb is a flight level: "decent 200" = FL200
        if v and P(0.4): s.slot([str(fl * 10 // 10)] if fl >= 100 else ["0" + str(fl)], "FL"); return
        s.o(R.choice(["fl", "level", "flight level"])).slot([str(fl)], "FL"); return
    if P(0.8): s.o(verb(R.choice(["descend", "climb"])) + R.choice([" and maintain", " to", ""]))
    else: s.o("maintain"); s.intents.add("maintain"); s.o("flight level").slot(spoken(str(fl)) if P(0.75) else [str(fl)], "FL"); return
    if P(0.2):  # "descend two zero zero" / "climb 240" without "flight level"
        s.slot(spoken(f"{fl:03d}") if P(0.6) else [str(fl)], "FL"); return
    s.o("flight level").slot(spoken(str(fl)) if P(0.75) else [str(fl)], "FL")


def c_speed(s, sloppy):
    kt = R.randrange(160, 300, 10 if P(0.8) else 5)
    s.intents.add("speed")
    if sloppy:
        if P(0.3): s.slot(["s" + str(kt)], "SPD"); return
        # always a speed word: a bare number is never a speed (ambiguous with levels)
        pre = R.choice(["speed", "spd", "reduce", "slow", "increase", "slow to", "reduce to", "speed"])
        if pre: s.o(pre)
        s.slot([str(kt)] if P(0.7) else [f"{kt}kt"], "SPD")
        if P(0.3): s.o(R.choice(["kt", "knots", "kts"]))
        return
    if P(0.3): s.o("maintain"); s.intents.add("maintain")
    else: s.o(R.choice(["reduce speed", "increase speed", "speed", "reduce speed to", "increase speed to", "reduce to", "slow to"]))
    s.slot(spoken(str(kt)) if P(0.75) else [str(kt)], "SPD")
    if P(0.6): s.o(R.choice(["knots", "knots", "kt"]))
    if P(0.1): s.o("or greater" if P(0.5) else "or less")


def fix_words(sloppy):
    f = R.choice(FIXES).lower()
    if any(c.isdigit() for c in f) and P(0.6):  # KK957 -> "kilo kilo nine fife seven" / "kk 801"
        if P(0.5): return [ALPHA[c] if c.isalpha() else R.choice(SPOKEN[c]) for c in f]
        i = next(i for i, c in enumerate(f) if c.isdigit()); return [f[:i], f[i:]]
    if not sloppy and P(0.08):
        return [ALPHA[c] if c.isalpha() else R.choice(SPOKEN[c]) for c in f]  # spelled phonetically
    return [typo(f) if P(0.5) else f]


def c_direct(s, sloppy):
    s.intents.add("direct")
    if sloppy: s.o(R.choice(["dct", "direct", "dir", "direct to", "proceed direct", "go direct"]))
    else: s.o(R.choice(["proceed direct", "proceed direct to", "direct", "direct to", "route direct", "cleared direct"]))
    s.slot(fix_words(sloppy), "FIX")


def c_direct_chain(s, sloppy):
    # "proceed direct PUGER then KK957": both fixes FIX slots, one direct intent
    s.intents.add("direct")
    s.o(R.choice(["dct", "direct", "proceed direct"]) if sloppy else R.choice(["proceed direct", "direct to", "proceed direct to"]))
    s.slot(fix_words(sloppy), "FIX")
    s.o(R.choice(["then", "then direct", "and then"]) if not sloppy or P(0.5) else "")
    s.slot(fix_words(sloppy), "FIX")


def c_deviation(s, sloppy):
    # reply to "request deviation … due weather": DEG slot (degrees) and LEFT/RIGHT give the limit
    if P(0.7):
        s.intents.add("deviation_approved")
        s.o(R.choice(["deviation approved", "deviation ok", "dev ok", "deviation approved", "approved deviation"]))
        if P(0.6):
            deg = R.randrange(5, 46, 5) if P(0.8) else R.randint(5, 45)
            if P(0.7): s.o(R.choice(["up to", "up to", "max", "not more than", ""]) or "up to")
            s.slot(spoken(str(deg)) if not sloppy and P(0.4) else [str(deg)], "DEG")
            if P(0.85): s.o(R.choice(["degrees", "degrees", "deg", "degree"]))
            d = R.choice(["LEFT", "RIGHT"])
            s.slot([d.lower()], d)
            if P(0.3): s.o("of track")
        elif P(0.3):
            d = R.choice(["LEFT", "RIGHT"]); s.slot([d.lower()], d)
        if P(0.2): s.o("report clear of weather")
    else:
        s.intents.add("deviation_unable")
        s.o(R.choice(["unable deviation", "deviation not approved", "negative deviation", "dev no", "deviation unable",
                      "deviation denied", "unable deviation due traffic"]))


def c_ils_via(s, sloppy):
    # "cleared ILS approach runway 32R via MOTKA": RWY slot, then the transition fix as a FIX slot
    s.intents.add("ils")
    s.o(R.choice(["ils", "cleared ils"]) if sloppy else R.choice(["cleared ils approach runway", "cleared for the ils approach runway"]))
    s.slot([R.choice(RUNWAYS).lower()], "RWY")
    s.o("via").slot(fix_words(sloppy), "FIX")


def c_hold(s, sloppy):
    s.intents.add("hold")
    if sloppy: s.o(R.choice(["hold", "hold at", "hold over"]))
    else: s.o(R.choice(["hold at", "hold over", "proceed to hold at", "hold as published at"]))
    s.slot(fix_words(sloppy), "FIX")
    if P(0.4): s.o(R.choice(["as published", "right hand pattern", "left turns", "expect further clearance in one zero minutes"]))


def c_star(s, sloppy):
    s.intents.add("resume_star")
    if sloppy: s.o(R.choice(["resume star", "resume own nav", "own nav", "rejoin star", "resume", "star"]))
    else: s.o(R.choice(["resume the star", "resume own navigation", "resume star", "rejoin the arrival", "resume standard arrival", "resume own navigation direct"]))
    if STARS and P(0.4):  # "resume GUPTA one golf arrival"
        name, num = R.choice(STARS).lower().split()
        s.o("resume" if sloppy else R.choice(["resume", "resume the", "rejoin", "resume standard arrival"]))
        s.slot([name], "FIX")
        if P(0.7): s.o(" ".join(spoken(num[:-1]) + [ALPHA[num[-1]]]) if not sloppy and P(0.6) else num)
        if P(0.6): s.o(R.choice(["arrival", "star", "arrival"]))


def c_descend_via(s, sloppy):
    # "descend via STAR", "descend via KAKAK three juliett arrival [to FL120 | except maintain 250 knots]" (DVS); not yet trained
    s.intents.add("descend_via")
    if sloppy: s.o(R.choice(["dvs", "descend via star", "desc via star", "via star"]))
    else:
        s.o("descend via")
        if STARS and P(0.5):
            name, num = R.choice(STARS).lower().split()
            s.slot([name], "FIX"); s.o(" ".join(spoken(num[:-1]) + [ALPHA[num[-1]]]) if P(0.6) else num)
            if P(0.6): s.o("arrival")
        else: s.o(R.choice(["star", "the star", "standard arrival"]))
    r = R.random()
    if r < 0.25: s.o(R.choice(["to", "to flight level"])).slot([str(R.randrange(70, 200, 10))], "LEVEL")
    elif r < 0.45: s.o(R.choice(["except maintain", "except"])).slot([str(R.choice([250, 230, 280]))], "SPEED").o(R.choice(["knots", "kt", ""]) or "knots")


def c_ils(s, sloppy):
    s.intents.add("ils")
    rw = R.choice(RUNWAYS)
    if sloppy:
        if P(0.3): s.slot(["ils" + rw.lower()], "RWY"); return
        s.o(R.choice(["ils", "cleared ils", "ils rwy", "app", "cleared ils runway"]))
        s.slot([rw.lower()], "RWY"); return
    if P(0.3): s.o(R.choice(["descend with the glide path", "intercept localiser", "establish localizer"]))
    s.o(R.choice(["cleared ils approach runway", "cleared ils runway", "cleared i l s approach runway", "cleared for the ils runway", "cleared ils"]))
    num, side = rw[:2], rw[2:]
    words = spoken(num)
    if side: words += [{"L": "left", "R": "right", "C": "center"}[side]]
    s.slot(words if P(0.7) else [rw.lower()], "RWY")


def c_ga(s, sloppy):
    s.intents.add("go_around")
    s.o(R.choice(["ga", "go around", "go-around", "goaround"]) if sloppy else R.choice(["go around", "go around i say again go around", "go around, climb as published"]))


def c_handoff(s, sloppy):
    s.intents.add("handoff")
    if sloppy: s.o(R.choice(["ho", "contact tower", "twr", "tower", "handoff", "monitor tower", "to tower"]))
    else: s.o(R.choice(["contact kuala lumpur tower", "contact tower", "contact tower one one eight decimal eight", "monitor tower one one eight eight", "contact tower good day", "switch to tower"]))
    if P(0.3): s.o(R.choice(["118.8", "one one eight decimal eight", "good day", "bye"]))


def c_expedite(s, sloppy):
    # "expedite descent through FL100" (level is not a new clearance → O), "at 2000 feet per minute" (RATE slot)
    s.intents.add("expedite")
    r = R.random()
    if r < 0.15: s.o(R.choice(["x", "exd", "exc"])); return
    s.o(R.choice(["expedite", "expedite descent", "expedite climb", "expedite your descent", "expedite your climb", "expd", "expidite"]))
    if r < 0.4:
        if P(0.35): s.o(R.choice(["through", "thru", "until passing"])).o("fl" + str(R.randrange(60, 250, 10))); return
        s.o(R.choice(["through", "thru", "until passing", "through flight level", "through fl"]))
        s.o(" ".join(spoken(str(R.randrange(60, 250, 10)))) if P(0.3) else str(R.choice([R.randrange(60, 250, 10), R.randrange(3000, 12001, 1000)])))
    elif r < 0.65:
        if P(0.5): s.o(R.choice(["descend", "climb", "rate"]))
        s.o(R.choice(["at", "at a rate of", ""]) or "at")
        fpm = R.randrange(1000, 4001, 500)
        s.slot(spoken(str(fpm)) if P(0.15) else [str(fpm)] if P(0.8) else [str(fpm // 1000), "thousand"] if fpm % 1000 == 0 else [str(fpm)], "RATE")
        s.o(R.choice(["feet per minute", "fpm", "ft per min", "feet per minute or greater", "fpm or more"]))


def c_orbit(s, sloppy):
    # "make two orbits right for spacing": ORBITS slot = count, LEFT/RIGHT = direction; "until advised" → extra intent
    s.intents.add("orbit")
    d = R.choice(["LEFT", "RIGHT"])
    if sloppy and P(0.4):  # short grammar: "orb l", "orb r2", "orb l*"
        s.o(R.choice(["orb", "orbit"]))
        n = R.choice(["", "", "1", "2", "3"])
        if n: s.slot([d[0].lower() + n], "ORBITS")
        else: s.slot([d[0].lower()], d)
        return
    n = R.choices([None, 1, 2, 3], [3, 4, 2, 1])[0]
    until = P(0.25)
    words = {1: ["one", "1", "a"], 2: ["two", "2"], 3: ["three", "3", "tree"]}
    if until and P(0.4):
        s.o(R.choice(["continue orbiting", "orbit", "keep orbiting"])).slot([d.lower()], d)
    else:
        s.o(R.choice(["make", "make", "carry out", "do", ""]) or "make")
        if n: s.slot([R.choice(words[n])], "ORBITS")
        s.o("orbits" if (n or 1) > 1 else R.choice(["orbit", "orbit", "three sixty", "360"]))
        s.slot([d.lower()], d)
    if until:
        s.intents.add("orbit_until_advised")
        s.o(R.choice(["until advised", "until further advised", "continue orbiting until advised", "until further notice"]))
    elif P(0.4): s.o(R.choice(["for spacing", "for sequencing", "for traffic", "for delay"]))


def c_maintain_present(s, sloppy):
    s.intents.add("maintain")
    s.o(R.choice(["maintain present heading", "continue present heading", "maintain present speed", "maintain level", "stop descent", "maintain", "fly present heading"]))


def c_say_again(s, sloppy):
    s.intents.add("say_again")
    s.o(R.choice(["say again", "say again your callsign", "say again please", "repeat", "sa", "station calling say again", "confirm callsign"]))


REPORTS = {
    "report_level": ["height", "altitude", "level", "flight level", "passing level", "your level", "hight", "altitde"],
    "report_heading": ["heading", "your heading", "headng"],
    "report_speed": ["speed", "indicated speed", "airspeed", "your speed", "sped"],
    "report_position": ["position", "distance", "your position", "distance to touchdown", "posit"],
    "report_intentions": ["intentions", "your intentions", "intentons"],
    "report_established": ["established", "established localiser", "established localizer", "localiser established", "established on the localiser"],
    "report_star": ["star", "arrival", "assigned star", "standard arrival", "your star"],
}


def c_report(s, sloppy):
    kind = R.choice(list(REPORTS))
    s.intents.add(kind)
    v = R.choice(["report", "say", "confirm", "say your", "report your", "confirm your", "what is your", "advise"] if sloppy else ["report", "say", "confirm", "report your", "say your"])
    obj = R.choice(REPORTS[kind]).split()
    if sloppy and P(0.25): v = perturb(v.split()[0], 1) + v[len(v.split()[0]):]
    if sloppy and P(0.2): i = R.randrange(len(obj)); obj[i] = perturb(obj[i], 1)
    if kind == "report_established" and P(0.4): v = R.choice(["report", "advise when", "report when"])
    s.o(v).o(" ".join(obj))


def c_expect(s, sloppy):
    # "expect ILS approach runway 32L": planned runway only, RWY slot
    s.intents.add("expect_approach")
    s.o(R.choice(["expect ils approach runway", "expect vectors ils", "expect runway", "expect ils", "exp", "expect"] if sloppy
                 else ["expect ils approach runway", "expect vectors for ils approach runway", "expect runway"]))
    rwy = R.choice(RUNWAYS)
    side = {"L": ["left"], "R": ["right"], "C": ["center"]}.get(rwy[2:], [])
    s.slot([rwy.lower()] if sloppy or P(0.5) else spoken(rwy[:2]) + side, "RWY")


CLAUSES = [(c_ils_via, 1.5), (c_deviation, 1), (c_direct_chain, 1.5), (c_expect, 1.5), (c_report, 3), (c_heading, 6), (c_altitude, 6), (c_fl, 3), (c_speed, 5), (c_direct, 4), (c_ils, 4), (c_ga, 1.5),
           (c_handoff, 1.5), (c_hold, 1.5), (c_star, 1.5), (c_expedite, 1), (c_orbit, 1.5), (c_maintain_present, 1), (c_say_again, 1)]
FNS, WTS = zip(*CLAUSES)

NONE_TEXT = ["roger", "wilco", "good morning", "hello", "thanks", "how are you", "what is the weather", "radar contact",
             "traffic twelve o clock five miles", "identified", "standby", "affirm", "negative", "lol", "ok", "check",
             "the quick brown fox", "cleared to land", "squawk ident", "qnh one zero one two", "help", "status",
             "test", "please", "what", "who is there", "nice", "cancel", "hmm", "tell me a joke", "correction"]


def none_sample(s):
    s.intents.add("none")
    for _ in range(R.randint(1, 2)):
        s.o(R.choice(NONE_TEXT))
    if P(0.2): s.o(str(R.randint(1, 9999)))


def sample():
    s = S()
    sloppy = P(0.4)
    if P(0.5 if not sloppy else 0.25):
        callsign(s)
        if P(0.2): s.o(R.choice(["radar contact", "good day", "kuala lumpur approach"]))
    if P(0.08):
        none_sample(s); return s
    n = R.choices([1, 2, 3, 4], [5, 4, 2, 0.5])[0]
    picked = []
    for _ in range(n):
        f = R.choices(FNS, WTS)[0]
        if f in picked: continue
        picked.append(f)
    for i, f in enumerate(picked):
        if i and not sloppy and P(0.4): s.o(R.choice(["and", "then"]))
        f(s, sloppy)
    if not sloppy and P(0.2) and "say_again" not in s.intents: callsign(s)  # trailing callsign
    return s


def finish(s):
    toks, tags = [], []
    for w, t in s.toks:  # retokenize exactly as runtime does; a word split in two keeps its slot
        parts = tokenize(w)
        for j, p in enumerate(parts):
            toks.append(p)
            tags.append(t if j == 0 or t == "O" else "I-" + t[2:])
    return {"tokens": toks, "tags": tags, "intents": sorted(s.intents)}


def generate(n, seed):
    R.seed(seed)
    return [finish(sample()) for _ in range(n)]


if __name__ == "__main__":
    for x in generate(15, 1):
        print(" ".join(f"{w}/{t}" if t != "O" else w for w, t in zip(x["tokens"], x["tags"])), x["intents"])

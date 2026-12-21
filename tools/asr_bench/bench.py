#!/usr/bin/env python3
"""ASR bake-off for spoken ATC commands, CPU only.

For each engine: word error rate against the reference texts, intent accuracy (the transcript and the reference both
go through the sim's own parser, fetched from the published image by fetch_parser.py; the callsign and the parsed
commands must match), and runtime (real-time factor). Usage: bench.py <dir with 01.oga … NN.oga>; references.txt
line N belongs to NN. Results go to results/ (not committed: the audio and transcripts are someone's voice).

The vocabulary the biased modes use (Whisper's initial prompt, Vosk's grammar, sherpa-onnx hotwords) is built from
airspace.json (airline telephony, fixes, STARs, runways) and the words of the Phrase rules in Phrase.kt, so nothing
here is a hand-kept word list.
"""
import json, os, re, subprocess, sys, tarfile, time, urllib.request, zipfile

import jiwer
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
CACHE = os.path.join(HERE, ".cache")
UA = {"User-Agent": "atc-sim/1.0"}
SR = 16000

AIRSPACE = json.load(open(os.path.join(ROOT, "server/src/main/resources/airports/WMKK/airspace.json")))
PHRASE_KT = open(os.path.join(ROOT, "shared/src/commonMain/kotlin/atc/Phrase.kt")).read()
NATO = ["alfa", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india", "juliett", "kilo", "lima",
        "mike", "november", "oscar", "papa", "quebec", "romeo", "sierra", "tango", "uniform", "victor", "whiskey",
        "x-ray", "yankee", "zulu"]
# spellings recognisers produce for the same letters
NATO_ALIASES = {"alpha": "a", "juliet": "j", "xray": "x", "whisky": "w"}
DIGITS = ["zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"]


# ---------------------------------------------------------------- vocabulary from the sim's own data
def phrase_words():
    """Literal words of the Phrase rules' regexes (and the phraseology list beside them)."""
    words = set()
    for rx in re.findall(r'Regex\("""(.*?)"""', PHRASE_KT, re.S):
        rx = re.sub(r"\(\?<?[!=][^)]*\)", " ", rx)          # drop lookarounds
        rx = re.sub(r"\[[^\]]*\]", " ", rx)                 # and character classes
        words.update(w for w in re.findall(r"[a-z]{2,}", rx))
    for block in re.findall(r'listOf\(((?:\s*"[a-z]+",?)+)', PHRASE_KT):
        words.update(re.findall(r'"([a-z]+)"', block))
    return words


def spoken_star(name):
    fix, rest = name.split(" ")
    return f"{fix.lower()} {DIGITS[int(rest[0])]} {NATO[ord(rest[1].lower()) - 97]} arrival"


def vocabulary():
    fixes = sorted({f["name"] if isinstance(f, dict) else f for f in AIRSPACE["fixes"]}, key=str) \
        if isinstance(AIRSPACE["fixes"], list) else sorted(AIRSPACE["fixes"].keys())
    return {
        "telephony": [a["telephony"] for a in AIRSPACE["airlines"]],
        "fixes": [f.upper() for f in fixes if re.fullmatch(r"[A-Za-z]{5}", f)],
        "stars": [s["name"] for s in AIRSPACE["stars"]],
        "runways": [r["id"] for r in AIRSPACE["runways"] if r.get("active", True)],
        "phrase": sorted(phrase_words()),
    }


def whisper_prompt(v):
    """A plausible transmission log: Whisper copies spellings (KAKAK, EGURI) and style from its prompt."""
    return ("Kuala Lumpur Approach. " + ", ".join(v["telephony"]) + ". Fixes " + ", ".join(v["fixes"]) + ". " +
            ", ".join(f"{s} arrival" for s in v["stars"]) + ". Runways " + ", ".join(v["runways"]) +
            ". Descend flight level 80, turn left heading 270, cleared ILS approach runway 32L, contact tower 118.8.")


def runway_spoken(r):
    side = {"L": "left", "R": "right", "C": "center"}
    return " ".join(DIGITS[int(c)] for c in r if c.isdigit()) + (" " + side[r[-1]] if r[-1] in side else "")


def grammar_words(v, model_words):
    """Vosk grammar: every word the commands use that the model knows; fixes it doesn't know are spelled (NATO)."""
    ws = set(DIGITS) | set(NATO) | set(NATO_ALIASES) | {"tree", "fife", "niner", "thousand", "hundred", "decimal",
                                                         "point", "left", "right", "center"}
    for t in v["telephony"]: ws.update(t.lower().split())
    for f in v["fixes"]: ws.add(f.lower())
    for s in v["stars"]: ws.update(spoken_star(s).split())
    for r in v["runways"]: ws.update(runway_spoken(r).split())
    ws.update(v["phrase"])
    known = sorted(w for w in ws if w in model_words)
    return known + ["[unk]"]


# ---------------------------------------------------------------- text normalisation
def spelled_to_fix(text, fixes):
    """'kilo alpha kilo alpha kilo' → KAKAK: a run of 2+ NATO words becomes its letters."""
    letters = {w: w[0] for w in NATO} | NATO_ALIASES
    out, run = [], []
    def flush():
        if len(run) >= 2: out.append("".join(letters[w] for w in run).upper())
        else: out.extend(run)
        run.clear()
    for w in text.split():
        lw = w.lower().strip(",.")
        if lw in letters: run.append(lw)
        else: flush(); out.append(w)
    flush()
    return " ".join(out)


def clean(text, v):
    """What the client would do before parsing: digit groups un-comma'd, spelled fixes joined."""
    t = re.sub(r"(?<=\d),(?=\d{3})", "", text)
    t = re.sub(r"(?<=[A-Za-z])(?=\d)", " ", t)                 # "Malaysian123" → "Malaysian 123"
    t = re.sub(r"\b(\d)(?:-|,? )(?=\d\b)", r"\1", t)          # digits read one by one: "1-2-3", "4, 5, 6" → 123
    t = re.sub(r"\b(\d)(?:-|,? )(?=\d\b)", r"\1", t)
    return spelled_to_fix(t, v["fixes"])


def for_wer(text):
    """Lower-case words, digits spoken one by one ('8000' → 'eight thousand', '270' → 'two seven zero')."""
    t = text.lower().replace("-", " ")
    t = re.sub(r"(?<=\d),(?=\d{3})", "", t)
    def num(m):
        s = m.group(0)
        if "." in s: a, b = s.split("."); return num_words(a) + " decimal " + num_words(b)
        if s.endswith("000") and len(s) <= 5: return num_words(s[:-3]) + " thousand"
        return num_words(s)
    t = re.sub(r"\d+(?:\.\d+)?", num, t)
    t = re.sub(r"[^a-z' ]", " ", t)
    spoken = {"tree": "three", "fife": "five", "niner": "nine", "juliett": "juliet", "alfa": "alpha"}
    return " ".join(spoken.get(w, w) for w in t.split())


def num_words(s): return " ".join(DIGITS[int(c)] for c in s)


# ---------------------------------------------------------------- the sim's parser
class Parser:
    def __init__(self):
        cp = open(os.path.join(CACHE, "parser", "classpath")).read().strip()
        self.p = subprocess.Popen(["java", "-cp", cp, "Parse"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, text=True, bufsize=1)

    def parse(self, line):
        self.p.stdin.write(line.replace("\n", " ") + "\n"); self.p.stdin.flush()
        cs, _, cmds = self.p.stdout.readline().rstrip("\n").partition("\t")
        return cs, cmds


# ---------------------------------------------------------------- engines
def download(url, dest):
    if os.path.exists(dest): return dest
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    print("  downloading", url, flush=True)
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA)) as r, open(dest + ".part", "wb") as f:
        while chunk := r.read(1 << 20): f.write(chunk)
    os.rename(dest + ".part", dest)
    return dest


def unpack(archive, into):
    if os.path.isdir(into): return into
    if archive.endswith(".zip"): zipfile.ZipFile(archive).extractall(os.path.dirname(into))
    else: tarfile.open(archive).extractall(os.path.dirname(into), filter="data")
    return into


def faster_whisper(name, prompt):
    from faster_whisper import WhisperModel
    m = WhisperModel(name, device="cpu", compute_type="int8", download_root=os.path.join(CACHE, "whisper"))
    def run(audio):
        segs, _ = m.transcribe(audio, language="en", beam_size=5, initial_prompt=prompt, vad_filter=False,
                               condition_on_previous_text=False)
        return " ".join(s.text.strip() for s in segs)
    return run


def moonshine(name):
    from moonshine_onnx import MoonshineOnnxModel, load_tokenizer
    m, tok = MoonshineOnnxModel(model_name=f"moonshine/{name}"), load_tokenizer()
    return lambda audio: tok.decode_batch(m.generate(audio[None, :].astype(np.float32)))[0]


VOSK_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"


def vosk_model():
    d = os.path.join(CACHE, "vosk", "vosk-model-small-en-us-0.15")
    unpack(download(VOSK_URL, d + ".zip"), d)
    return d


def vosk_vocab(d):
    """The model's words, from the symbol table inside graph/Gr.fst (small models ship no words.txt)."""
    import struct
    b = open(os.path.join(d, "graph", "Gr.fst"), "rb").read()
    magic = struct.pack("<i", 2125658996); i = b.find(magic)
    while i >= 0:
        p = i + 4; n = struct.unpack("<i", b[p:p + 4])[0]; p += 4; name = b[p:p + n]; p += n
        if name.endswith(b"words.txt"):
            _, size = struct.unpack("<qq", b[p:p + 16]); p += 16; out = set()
            for _ in range(size):
                ln = struct.unpack("<i", b[p:p + 4])[0]; p += 4; out.add(b[p:p + ln].decode()); p += ln + 8
            return out
        i = b.find(magic, i + 1)
    return set()


def vosk(grammar):
    import vosk as vk
    vk.SetLogLevel(-1)
    m = vk.Model(vosk_model())
    def run(audio):
        rec = vk.KaldiRecognizer(m, SR, json.dumps(grammar)) if grammar else vk.KaldiRecognizer(m, SR)
        rec.AcceptWaveform((np.clip(audio, -1, 1) * 32767).astype(np.int16).tobytes())
        return json.loads(rec.FinalResult())["text"]
    return run


SHERPA = "sherpa-onnx-streaming-zipformer-en-2023-06-26"


def sherpa(hotwords):
    import sherpa_onnx
    d = os.path.join(CACHE, "sherpa", SHERPA)
    unpack(download(f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{SHERPA}.tar.bz2", d + ".tar.bz2"), d)
    f = lambda pat: next(os.path.join(d, x) for x in sorted(os.listdir(d)) if re.fullmatch(pat, x))
    kw = {}
    if hotwords:
        hw = os.path.join(CACHE, "sherpa", "hotwords.txt")
        with open(hw, "w") as h: h.write("\n".join(w.upper() for w in hotwords) + "\n")
        vocab = os.path.join(d, "bpe.vocab")
        if not os.path.exists(vocab):  # the release ships bpe.model only: export its pieces with their scores
            import sentencepiece as spm
            sp = spm.SentencePieceProcessor(model_file=f(r"bpe\.model"))
            with open(vocab, "w") as out:
                for i in range(sp.get_piece_size()): out.write(f"{sp.id_to_piece(i)}\t{sp.get_score(i)}\n")
        kw = dict(hotwords_file=hw, hotwords_score=2.0, modeling_unit="bpe", bpe_vocab=vocab)
    rec = sherpa_onnx.OnlineRecognizer.from_transducer(
        tokens=f(r"tokens\.txt"), encoder=f(r"encoder.*int8\.onnx"), decoder=f(r"decoder.*\.onnx"),
        joiner=f(r"joiner.*int8\.onnx"), num_threads=2, sample_rate=SR, decoding_method="modified_beam_search", **kw)
    def run(audio):
        s = rec.create_stream()
        s.accept_waveform(SR, audio); s.accept_waveform(SR, np.zeros(int(0.6 * SR), dtype=np.float32)); s.input_finished()
        while rec.is_ready(s): rec.decode_stream(s)
        return rec.get_result(s).lower()
    return run


# ---------------------------------------------------------------- the bake-off
def load(path):
    raw = subprocess.check_output(["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", str(SR), "-f", "f32le", "-"])
    return np.frombuffer(raw, dtype=np.float32).copy()


def main():
    src = sys.argv[1]
    refs = [l.strip() for l in open(os.path.join(HERE, "references.txt")) if l.strip()]
    clips = []
    for i, ref in enumerate(refs, 1):
        p = next((os.path.join(src, f"{i:02d}.{e}") for e in ("oga", "ogg", "opus", "wav") if os.path.exists(os.path.join(src, f"{i:02d}.{e}"))), None)
        if p: clips.append((i, ref, load(p)))
    total_audio = sum(len(a) for _, _, a in clips) / SR
    v = vocabulary()
    prompt = whisper_prompt(v)
    gram = grammar_words(v, vosk_vocab(vosk_model()))
    hot = v["fixes"] + v["telephony"] + [spoken_star(s) for s in v["stars"]]
    engines = []
    for w in ("tiny.en", "base.en", "small.en", "distil-small.en"):
        engines += [(f"whisper {w}", lambda w=w: faster_whisper(w, None)), (f"whisper {w} +prompt", lambda w=w: faster_whisper(w, prompt))]
    engines += [("moonshine tiny", lambda: moonshine("tiny")), ("moonshine base", lambda: moonshine("base")),
                ("vosk small (free)", lambda: vosk(None)), ("vosk small (grammar)", lambda: vosk(gram)),
                ("sherpa zipformer", lambda: sherpa(None)), ("sherpa zipformer +hotwords", lambda: sherpa(hot))]
    only = os.environ.get("ENGINES")
    if only: engines = [e for e in engines if any(k in e[0] for k in only.split(","))]
    parser = Parser()
    ref_parsed = [parser.parse(r) for _, r, _ in clips]
    os.makedirs(os.path.join(HERE, "results"), exist_ok=True)
    rows, detail = [], {}
    for name, make in engines:
        print(name, flush=True)
        try:
            run = make()
            run(clips[0][2][: SR])  # warm-up: model load and first-call costs stay out of the timing
            hyps, t0 = [], time.perf_counter()
            for _, _, a in clips: hyps.append(run(a))
            secs = time.perf_counter() - t0
        except Exception as e:  # an engine that can't run here is reported, not fatal
            rows.append((name, None, None, None, f"error: {type(e).__name__}: {e}"[:120])); print("  ", rows[-1][-1]); continue
        cleaned = [clean(h, v) for h in hyps]
        wer = jiwer.wer([for_wer(r) for _, r, _ in clips], [for_wer(h) for h in cleaned])
        parsed = [parser.parse(h) for h in cleaned]
        ok = [p == r and r[1] != "" for p, r in zip(parsed, ref_parsed)]
        rows.append((name, wer, sum(ok) / len(ok), secs / total_audio, ""))
        detail[name] = [{"clip": i, "ref": r, "hyp": h, "cleaned": c, "parsed": list(p), "expected": list(e), "ok": o}
                        for (i, r, _), h, c, p, e, o in zip(clips, hyps, cleaned, parsed, ref_parsed, ok)]
        print(f"   WER {wer:.1%}  intent {sum(ok)}/{len(ok)}  RTF {secs / total_audio:.2f}", flush=True)
    with open(os.path.join(HERE, "results", "detail.json"), "w") as f: json.dump(detail, f, indent=1)
    lines = ["| engine | WER | intent | RTF (CPU, 2 threads) | note |", "|---|---|---|---|---|"]
    for n, w, i, r, note in rows:
        lines.append(f"| {n} | {'' if w is None else f'{w:.1%}'} | {'' if i is None else f'{i:.0%}'} | {'' if r is None else f'{r:.2f}'} | {note} |")
    table = "\n".join(lines)
    open(os.path.join(HERE, "results", "results.md"), "w").write(f"{len(clips)} clips, {total_audio:.0f} s of audio\n\n{table}\n")
    print(table)


if __name__ == "__main__":
    main()

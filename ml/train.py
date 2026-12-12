"""Train the parser on synthetic data, evaluate on a held-out synthetic set and the hand-written set, export ONNX."""
import json, sys, time
from pathlib import Path
import torch, torch.nn as nn
import gen
from model import Parser, char_ids, CHARS, MAX_CHARS

torch.manual_seed(0)
OUT = gen.RES / "nlu"
N_TRAIN = int(sys.argv[1]) if len(sys.argv) > 1 else 80000
EPOCHS = int(sys.argv[2]) if len(sys.argv) > 2 else 8
TI = {t: i for i, t in enumerate(gen.TAGS)}
II = {t: i for i, t in enumerate(gen.INTENTS)}


def batchify(xs):
    W = max(len(x["tokens"]) for x in xs) or 1
    ch = torch.zeros(len(xs), W, MAX_CHARS, dtype=torch.long)
    mask = torch.zeros(len(xs), W)
    tags = torch.full((len(xs), W), -100, dtype=torch.long)
    ints = torch.zeros(len(xs), len(II))
    for b, x in enumerate(xs):
        for w, (t, g) in enumerate(zip(x["tokens"], x.get("tags") or ["O"] * len(x["tokens"]))):
            ch[b, w] = torch.tensor(char_ids(t)); mask[b, w] = 1; tags[b, w] = TI[g]
        for i in x["intents"]: ints[b, II[i]] = 1
    return ch, mask, tags, ints


def load_handwritten():
    out = []
    for line in (Path(__file__).parent / "handwritten.tsv").read_text().splitlines():
        if not line.strip() or line.startswith("#"): continue
        text, intents, slots = (line.split("\t") + [""])[:3]
        toks = gen.tokenize(text)
        out.append({"text": text, "tokens": toks, "intents": sorted(intents.split(",")),
                    "slots": sorted(s for s in slots.split(";") if s)})
    return out


def decode(tags, toks):
    """BIO → sorted 'LABEL=words' strings."""
    spans, cur = [], None
    for t, w in zip(tags, toks):
        if t.startswith("B-") or (t.startswith("I-") and (cur is None or cur[0] != t[2:])):
            cur = [t[2:], [w]]; spans.append(cur)
        elif t.startswith("I-"): cur[1].append(w)
        else: cur = None
    return sorted(f"{l}={' '.join(ws)}" for l, ws in spans)


def predict(model, xs):
    model.eval()
    with torch.no_grad():
        ch, mask, _, _ = batchify(xs)
        tl, il = model(ch, mask)
    res = []
    for b, x in enumerate(xs):
        tags = [gen.TAGS[i] for i in tl[b, :len(x["tokens"])].argmax(-1).tolist()]
        p = torch.sigmoid(il[b])
        ints = sorted(gen.INTENTS[i] for i in range(len(II)) if p[i] > 0.5) or ["none"]
        res.append((tags, ints))
    return res


def evaluate(model, xs, name, show=0):
    exact = ia = sa = 0
    bad = []
    for i in range(0, len(xs), 512):
        chunk = xs[i:i + 512]
        for x, (tags, ints) in zip(chunk, predict(model, chunk)):
            slots = decode(tags, x["tokens"])
            gold = x["slots"] if "slots" in x else decode(x["tags"], x["tokens"])
            ok_i, ok_s = ints == x["intents"], slots == gold
            ia += ok_i; sa += ok_s; exact += ok_i and ok_s
            if not (ok_i and ok_s): bad.append((" ".join(x["tokens"]), ints, slots, x["intents"], gold))
    n = len(xs)
    print(f"{name}: n={n} intent-acc={ia / n:.3f} slot-acc={sa / n:.3f} exact={exact / n:.3f}")
    for b in bad[:show]: print("  ✗", b)
    return exact / n


def main():
    train = gen.generate(N_TRAIN, 1)
    test = gen.generate(5000, 999)
    hand = load_handwritten()
    model = Parser(len(gen.TAGS), len(gen.INTENTS))
    print("params", sum(p.numel() for p in model.parameters()))
    opt = torch.optim.AdamW(model.parameters(), 2e-3, weight_decay=1e-4)
    steps = EPOCHS * (len(train) // 64)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, 3e-3, total_steps=steps)
    ce, bce = nn.CrossEntropyLoss(ignore_index=-100), nn.BCEWithLogitsLoss()
    g = torch.Generator().manual_seed(0)
    for ep in range(EPOCHS):
        model.train(); t0 = time.time(); tot = 0
        for idx in torch.randperm(len(train), generator=g).split(64):
            if len(idx) < 64: continue
            ch, mask, tags, ints = batchify([train[i] for i in idx])
            tl, il = model(ch, mask)
            loss = ce(tl.reshape(-1, tl.shape[-1]), tags.reshape(-1)) + bce(il, ints)
            opt.zero_grad(); loss.backward(); nn.utils.clip_grad_norm_(model.parameters(), 1.0); opt.step(); sched.step()
            tot += loss.item()
        print(f"epoch {ep + 1} loss {tot / (len(train) // 64):.4f} {time.time() - t0:.0f}s")
        evaluate(model, test, " synthetic")
    export(model)
    evaluate(model, test, "synthetic held-out", show=5)
    evaluate(model, hand, "hand-written", show=60)


def export(model):
    OUT.mkdir(parents=True, exist_ok=True)
    model.eval()
    ch = torch.zeros(1, 5, MAX_CHARS, dtype=torch.long); mask = torch.ones(1, 5)
    torch.onnx.export(model, (ch, mask), OUT / "model.onnx", input_names=["chars", "mask"],
                      output_names=["tags", "intents"], dynamic_axes={"chars": {0: "b", 1: "w"}, "mask": {0: "b", 1: "w"}},
                      opset_version=17, dynamo=False)
    (OUT / "vocab.json").write_text(json.dumps({"chars": CHARS, "maxChars": MAX_CHARS, "pad": 0, "unk": 1,
                                                "tags": gen.TAGS, "intents": gen.INTENTS}, indent=1))
    torch.save(model.state_dict(), Path(__file__).parent / "model.pt")
    print("onnx bytes", (OUT / "model.onnx").stat().st_size)


if __name__ == "__main__":
    main()

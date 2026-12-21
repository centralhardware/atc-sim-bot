# Neural command parser (ml/)

A tiny, non-LLM parser for free-text controller instructions. The bot tries the strict short grammar first
(`H270 A50 DCT VKL`); only text it can't read goes to this model, and a low-confidence parse is answered "Say again".

* **Input**: the message lower-cased and split on non-alphanumerics (same rule in `gen.tokenize` and `Nlu.tokenize`).
* **Model** (`model.py`): per-word char-CNN (kernels 2/3/4) → 2-layer BiGRU over the words →
  a BIO slot tag per word (`CALLSIGN LEFT RIGHT HDG ALT FL SPD FIX RWY`) and a multi-label intent head
  (`heading altitude flight_level speed direct resume_star ils go_around handoff hold maintain expedite say_again none`).
  Only characters are embedded, so unseen fix names and typos still get tagged; ~340k params, ~1.3 MB ONNX.
* **Data** (`gen.py`): synthetic, from templates + perturbations: full ICAO phraseology with spoken digits
  (tree/fife/niner), plain digits, sloppy shorthand (`left 270 down 5k`, `H270 A50`), typos, phonetically spelled
  fixes, optional callsigns. Fixes, runways and airlines come from `src/main/resources/airports/WMKK/airspace.json`.
* **Hand-written test set**: `handwritten.tsv`, realistic lines not produced by the generator.
* **Kotlin side**: `src/main/kotlin/atc/Nlu.kt` runs the ONNX model (onnxruntime), turns slot words into numbers
  (spoken digits, `thousand`/`hundred`, `5k`, `A50`, `FL120`), snaps fixes/runways/callsigns to airspace.json by edit
  distance, and builds `Cmd`s.

## Run

```
pip install torch onnx onnxruntime        # CPU is fine
python3 gen.py                            # preview samples
python3 train.py [n_train=80000] [epochs=8]
```

`train.py` prints accuracy on a held-out synthetic set and on `handwritten.tsv`, then writes
`src/main/resources/nlu/model.onnx` and `vocab.json` (char vocab, tag and intent lists). Commit both.

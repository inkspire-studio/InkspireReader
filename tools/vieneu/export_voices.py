"""Exports VieNeu-TTS v3 Nano's preset voices and null (unconditional) voice as Inkspire assets.

voices.json lists each voice's name, description and gender in the model's order, with the default first; voices.bin holds,
per voice in that order, a 192-float speaker embedding then 50x256 floats of style tokens; null_voice.bin is the same layout
for the null voice the guidance subtracts. All floats are little-endian.

Needs the `vieneu` package (pip install vieneu) and network access to Hugging Face. Run:
    python tools/vieneu/export_voices.py app/src/main/assets/vieneu
"""
import json
import sys
from pathlib import Path
import numpy as np
from vieneu.v3nano import _NANO_REPO
from huggingface_hub import hf_hub_download
import vieneu

sys.stdout.reconfigure(encoding="utf-8")
out = Path(sys.argv[1]); out.mkdir(parents=True, exist_ok=True)
data = json.loads((Path(vieneu.__file__).parent / "assets" / "voices_v3_nano.json").read_text(encoding="utf-8"))
names = list(data["presets"])
default = data.get("default_voice") or names[0]
names.remove(default); names.insert(0, default)
index, blobs = [], []
for name in names:
    v = data["presets"][name]
    spk = np.asarray(v["speaker_emb"], dtype="<f4").reshape(192)
    style = np.asarray(v["style"], dtype="<f4").reshape(50, 256)
    blobs += [spk, style.reshape(-1)]
    index.append({"name": name, "description": v.get("description", ""), "gender": v.get("gender", "")})
np.concatenate(blobs).astype("<f4").tofile(out / "voices.bin")
c = np.load(hf_hub_download(_NANO_REPO, "constants.npz", revision="58743fbdfbc6675cfdbe7b6f6d75489660cb16d9"))
print("null shapes", c["null_spk"].shape, c["null_style"].shape)
np.concatenate([c["null_spk"].astype("<f4").reshape(-1), c["null_style"].astype("<f4").reshape(-1)]).tofile(out / "null_voice.bin")
(out / "voices.json").write_text(json.dumps({"voices": index}, ensure_ascii=False, indent=1), encoding="utf-8")
print(json.dumps(index, ensure_ascii=False))

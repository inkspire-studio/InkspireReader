"""Exports VieNeu-TTS v3 Turbo's preset voices as Inkspire assets.

turbo_voices.json lists each voice's name, description and number of reference frames, in the model's order with the default
first. turbo_voices.bin holds, per voice in that order, a 192-float speaker embedding, then its reference frames as 16
codes each (MOSS codec, 12.5 frames per second) stored as int16. All little-endian.

The presets ship with the `vieneu` Python package, not with the model on Hugging Face, so they come from the package's
voices_v3_turbo.json; the trailing encoder pad frame is dropped as the package does. Needs `pip install vieneu==3.8.6`. Run:
    python tools/vieneu/export_turbo_voices.py app/src/main/assets/vieneu
"""
import json
import sys
from pathlib import Path
import numpy as np
import vieneu
from vieneu_utils.core_utils import strip_encoder_pad_frame

sys.stdout.reconfigure(encoding="utf-8")
out = Path(sys.argv[1]); out.mkdir(parents=True, exist_ok=True)
data = json.loads((Path(vieneu.__file__).parent / "assets" / "voices_v3_turbo.json").read_text(encoding="utf-8"))
names = list(data["presets"])
default = data.get("default_voice") or names[0]
names.remove(default); names.insert(0, default)
index, blobs = [], []
for name in names:
    v = data["presets"][name]
    speaker = np.asarray(v["speaker_emb"], dtype="<f4").reshape(192)
    codes = strip_encoder_pad_frame(np.asarray(v["codes"], dtype=np.int64))
    assert codes.ndim == 2 and codes.shape[1] == 16 and codes.max() < 1024 and codes.min() >= 0
    blobs.append(speaker.tobytes() + codes.astype("<i2").tobytes())
    index.append({"name": name, "description": v.get("description", ""), "frames": int(codes.shape[0])})
(out / "turbo_voices.bin").write_bytes(b"".join(blobs))
(out / "turbo_voices.json").write_text(json.dumps({"voices": index}, ensure_ascii=False, indent=1), encoding="utf-8")
print(json.dumps(index, ensure_ascii=False))

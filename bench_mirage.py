import os, time, json
os.environ.setdefault("CACTUS_TELEMETRY", "0")
from PIL import Image
import cactus
from cactus.agent.runtime import _lib

lib = _lib()
lib.cactus_set_threads(8)

img = Image.open("deps/mirage_overview.png").convert("RGB").resize((384, 512))
rgb = img.tobytes()  # packed RGB24, w=384 h=512

v = cactus.Mirage()
print("models:", lib.cactus_models())

def bench(label, **settings):
    times = []
    out = None
    for i in range(8):
        t0 = time.time()
        out = v.describe(rgb, width=384, height=512, **settings)
        times.append(time.time() - t0)
    obj_n = len(out.get("objects", []))
    txt_n = len(out.get("text", []))
    print(f"{label}: n={len(times)} avg={sum(times)/len(times)*1000:.0f}ms min={min(times)*1000:.0f}ms max={max(times)*1000:.0f}ms objs={obj_n} text={txt_n}")
    return out

bench("obj+text", sections=["objects", "text"], fields=["bbox", "score"], conf=0.4, max_objects=15, max_text_lines=10, max_tokens=96)
bench("obj+text+mask", sections=["objects", "text"], fields=["bbox", "score", "mask"], mask_format="polygons", conf=0.4, max_objects=15, max_text_lines=10, max_tokens=96)
bench("full7", sections=["scene", "objects", "text", "regions", "relations", "events", "reasoning"], fields=["bbox", "score", "mask"], mask_format="polygons", conf=0.4, max_objects=15, max_tokens=192)
o = bench("obj+text+scene", sections=["scene", "objects", "text"], fields=["bbox", "score"], conf=0.4, max_objects=15, max_tokens=128)
print(json.dumps(o, indent=1)[:1200])

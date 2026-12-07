import time, json, os
os.environ.setdefault("CACTUS_TELEMETRY", "0")
import cactus

img = os.path.join(os.path.dirname(__file__), "deps", "mirage_overview.png")
t0 = time.time(); v = cactus.Mirage(); print("load s:", round(time.time() - t0, 2), flush=True)

t0 = time.time(); r = v.describe(img); dt = time.time() - t0
print("full describe s:", round(dt, 2), flush=True)
with open("test_full.json", "w") as f: json.dump(r, f, indent=1)

t0 = time.time()
r2 = v.describe(img, sections=["scene", "objects", "text"], fields=["bbox", "score", "mask"], mask_format="polygons", conf=0.3)
dt2 = time.time() - t0
print("objects+text describe s:", round(dt2, 2), flush=True)
with open("test_objects.json", "w") as f: json.dump(r2, f, indent=1)

# latency on a phone-sized frame simulating camera input
import numpy as np
t0 = time.time()
r3 = v.describe(img, sections=["objects", "text"], fields=["bbox", "score"], conf=0.3, max_objects=20, max_tokens=128)
print("objects-only describe s:", round(time.time() - t0, 2), flush=True)
with open("test_objonly.json", "w") as f: json.dump(r3, f, indent=1)
print("DONE", flush=True)

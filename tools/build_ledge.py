"""Build the white ledge used by the seated companion pose."""

import json
from pathlib import Path
import struct

from build_booth import Face


FRONT = .17
BACK = -.48
WIDTH = 1.28
DEPTH = FRONT - BACK
MID = (FRONT + BACK) / 2
FACES = (
    Face("top", (0, 1, MID), (1, 0, 0), (0, 0, -1), (0, 1, 0), WIDTH, DEPTH, (.924, .922, .911)),
    Face("front", (0, .5, FRONT), (1, 0, 0), (0, 1, 0), (0, 0, 1), WIDTH, 1, (.871, .868, .855)),
    Face("back", (0, .5, BACK), (-1, 0, 0), (0, 1, 0), (0, 0, -1), WIDTH, 1, (.833, .837, .833)),
    Face("left", (-WIDTH / 2, .5, MID), (0, 0, 1), (0, 1, 0), (-1, 0, 0), DEPTH, 1, (.859, .861, .848)),
    Face("right", (WIDTH / 2, .5, MID), (0, 0, -1), (0, 1, 0), (1, 0, 0), DEPTH, 1, (.823, .828, .819)),
)
vertices = bytearray()
faces = []
for side in FACES:
    base = len(vertices) // 16
    for u, v in ((-.5, -.5), (.5, -.5), (.5, .5), (-.5, .5)):
        point = [side.center[axis] + side.across[axis] * side.width * u + side.up[axis] * side.height * v
                 for axis in range(3)]
        shade = .93 + .07 * point[1]
        rgba = [round(255 * c * shade) for c in side.reflection] + [255]
        vertices.extend(struct.pack("<3f4B", *point, *rgba))
    faces.extend(base + i for i in (0, 1, 2, 0, 2, 3))

indices = struct.pack(f"<{len(faces)}H", *faces)
binary = bytes(vertices) + indices
model = {
    "asset": {"version": "2.0", "generator": "Prism Pod ledge generator"},
    "scene": 0, "scenes": [{"nodes": [0]}], "nodes": [{"name": "BoothLedge", "mesh": 0}],
    "meshes": [{"primitives": [{"attributes": {"POSITION": 0, "COLOR_0": 1}, "indices": 2, "material": 0}]}],
    "extensionsUsed": ["KHR_materials_unlit"],
    "materials": [{"name": "Matte white ledge", "extensions": {"KHR_materials_unlit": {}}}],
    "buffers": [{"byteLength": len(binary)}],
    "bufferViews": [
        {"buffer": 0, "byteLength": len(vertices), "byteStride": 16, "target": 34962},
        {"buffer": 0, "byteOffset": len(vertices), "byteLength": len(indices), "target": 34963},
    ],
    "accessors": [
        {"bufferView": 0, "componentType": 5126, "count": len(vertices) // 16, "type": "VEC3",
         "min": [-WIDTH / 2, 0, BACK], "max": [WIDTH / 2, 1, FRONT]},
        {"bufferView": 0, "byteOffset": 12, "componentType": 5121, "normalized": True,
         "count": len(vertices) // 16, "type": "VEC4"},
        {"bufferView": 1, "componentType": 5123, "count": len(faces), "type": "SCALAR"},
    ],
}
header = json.dumps(model, separators=(",", ":")).encode("utf-8")
header += b" " * (-len(header) % 4)
binary += b"\0" * (-len(binary) % 4)
data = struct.pack("<4sII", b"glTF", 2, 28 + len(header) + len(binary))
data += struct.pack("<I4s", len(header), b"JSON") + header
data += struct.pack("<I4s", len(binary), b"BIN\0") + binary
output = Path(__file__).resolve().parents[1] / "app/src/main/assets/world/ledge.glb"
output.write_bytes(data)
print(output)

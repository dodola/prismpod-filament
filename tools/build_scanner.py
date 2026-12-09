"""Build the translucent mint scan ring for native calibration."""

from math import cos, sin, tau
from pathlib import Path
import json
import struct


SEGMENTS = 64
STRIDE = 28
# Height, radius, and linear RGBA from the lower halo to the upper halo.
PROFILE = (
    (-0.035, 0.85, (45, 186, 185, 0)),
    (-0.018, 0.85, (38, 185, 175, 52)),
    (-0.007, 0.85, (55, 209, 192, 143)),
    (0.000, 0.861, (106, 240, 215, 229)),
    (0.008, 0.85, (63, 219, 200, 131)),
    (0.019, 0.85, (47, 197, 182, 44)),
    (0.035, 0.85, (48, 193, 182, 0)),
)


def glb():
    vertices = bytearray()
    indices = bytearray()
    for y, radius, color in PROFILE:
        for step in range(SEGMENTS):
            angle = tau * step / SEGMENTS
            x, z = cos(angle), sin(angle)
            vertices += struct.pack("<6f4B", x * radius, y, z * radius, x, 0, z, *color)
    for layer in range(len(PROFILE) - 1):
        for step in range(SEGMENTS):
            across = (step + 1) % SEGMENTS
            a, b = layer * SEGMENTS + step, layer * SEGMENTS + across
            c, d = b + SEGMENTS, a + SEGMENTS
            indices += struct.pack("<6H", a, d, c, a, c, b)

    vertex_count = len(vertices) // STRIDE
    radius = max(point[1] for point in PROFILE)
    document = {
        "asset": {"version": "2.0", "generator": "Prism Pod scanner generator"},
        "extensionsUsed": ["KHR_materials_unlit"],
        "scene": 0, "scenes": [{"nodes": [0]}],
        "nodes": [{"name": "Mint calibration sweep", "mesh": 0}],
        "meshes": [{"primitives": [{
            "attributes": {"POSITION": 0, "NORMAL": 1, "COLOR_0": 2},
            "indices": 3, "material": 0,
        }]}],
        "materials": [{
            "alphaMode": "BLEND", "doubleSided": True,
            "extensions": {"KHR_materials_unlit": {}},
            "pbrMetallicRoughness": {"metallicFactor": 0, "roughnessFactor": 1},
        }],
        "buffers": [{"byteLength": len(vertices) + len(indices)}],
        "bufferViews": [
            {"buffer": 0, "byteOffset": 0, "byteLength": len(vertices), "byteStride": STRIDE, "target": 34962},
            {"buffer": 0, "byteOffset": len(vertices), "byteLength": len(indices), "target": 34963},
        ],
        "accessors": [
            {"bufferView": 0, "byteOffset": 0, "componentType": 5126, "count": vertex_count,
             "type": "VEC3", "min": [-radius, PROFILE[0][0], -radius], "max": [radius, PROFILE[-1][0], radius]},
            {"bufferView": 0, "byteOffset": 12, "componentType": 5126, "count": vertex_count, "type": "VEC3"},
            {"bufferView": 0, "byteOffset": 24, "componentType": 5121, "count": vertex_count,
             "type": "VEC4", "normalized": True},
            {"bufferView": 1, "componentType": 5123, "count": len(indices) // 2, "type": "SCALAR",
             "min": [0], "max": [vertex_count - 1]},
        ],
    }
    description = json.dumps(document, separators=(",", ":")).encode("utf-8")
    description += b" " * (-len(description) % 4)
    binary = vertices + indices
    binary += b"\x00" * (-len(binary) % 4)
    return b"".join((
        struct.pack("<4sII", b"glTF", 2, 28 + len(description) + len(binary)),
        struct.pack("<I4s", len(description), b"JSON"), description,
        struct.pack("<I4s", len(binary), b"BIN\x00"), binary,
    ))


if __name__ == "__main__":
    output = Path(__file__).resolve().parents[1] / "app/src/main/assets/world/scanner.glb"
    output.parent.mkdir(parents=True, exist_ok=True)
    data = glb()
    output.write_bytes(data)
    print(f"{output}: {len(data):,} bytes")

"""Build the depth-tested light surfaces for the exhibit controls."""

import json
import math
from pathlib import Path
import struct


SEGMENTS = 96
# Linear RGB and coverage, from the orange core to the edge of the reflected light.
ORANGE = (255, 86, 12)
WARM = (255, 126, 36)
ORBIT = (
    (-.16, *WARM, 0), (-.09, *WARM, 20), (-.024, *ORANGE, 73),
    (-.007, *ORANGE, 218), (0, 255, 162, 76, 255),
    (.007, *ORANGE, 218), (.024, *ORANGE, 73), (.09, *WARM, 20), (.16, *WARM, 0),
)


def annuli(profile, radius_x, radius_y, height, floor):
    vertices, indices = [], []
    for offset, red, green, blue, alpha in profile:
        for step in range(SEGMENTS):
            angle = step * math.tau / SEGMENTS
            u = (radius_x + offset) * math.sin(angle)
            v = (radius_y + offset) * math.cos(angle)
            position = (u, height, v) if floor else (u, v, height)
            # Filament 1.75's glTF unlit material applies vertex color after premultiplication.
            # A transparent vertex must contribute neither coverage nor light to that blend.
            rgb = tuple(round(channel * alpha / 255) for channel in (red, green, blue))
            vertices.append((*position, *rgb, alpha))
    for layer in range(len(profile) - 1):
        for step in range(SEGMENTS):
            a = layer * SEGMENTS + step
            b = layer * SEGMENTS + (step + 1) % SEGMENTS
            indices.extend((a, b, b + SEGMENTS, a, b + SEGMENTS, a + SEGMENTS))
    return vertices, indices


def halo(radius, depth, floor):
    # Both axes start at zero so the inner ring fills the center of the light patch.
    profile = tuple((radius * level, *color, alpha) for level, color, alpha in (
        (0, (255, 169, 86), 192), (.16, WARM, 130), (.35, WARM, 64),
        (.64, WARM, 19), (1, WARM, 0),
    ))
    return annuli(profile, 0, 0, depth, floor)


def build():
    shapes = {
        "Orbit": annuli(ORBIT, 1.10, 1.20, .014, True),
        "LensGlow": halo(.28, .017, True),
        "WallGlow": halo(1, 0, False),
    }
    data = bytearray()
    model = {
        "asset": {"version": "2.0", "generator": "Prism Pod projection generator"},
        "extensionsUsed": ["KHR_materials_unlit"],
        "scene": 0, "scenes": [{"nodes": list(range(len(shapes)))}],
        "nodes": [], "meshes": [], "materials": [], "bufferViews": [], "accessors": [],
    }
    for mesh, (name, (vertices, indices)) in enumerate(shapes.items()):
        offset = len(data)
        data.extend(b"".join(struct.pack("<3f4B", *vertex) for vertex in vertices))
        vertex_size = len(data) - offset
        data.extend(struct.pack(f"<{len(indices)}H", *indices))
        index_size = len(data) - offset - vertex_size
        data.extend(b"\0" * (-len(data) % 4))
        view, accessor = len(model["bufferViews"]), len(model["accessors"])
        model["bufferViews"].extend([
            {"buffer": 0, "byteOffset": offset, "byteLength": vertex_size, "byteStride": 16, "target": 34962},
            {"buffer": 0, "byteOffset": offset + vertex_size, "byteLength": index_size, "target": 34963},
        ])
        model["accessors"].extend([
            {"bufferView": view, "componentType": 5126, "count": len(vertices), "type": "VEC3",
             "min": [min(vertex[axis] for vertex in vertices) for axis in range(3)],
             "max": [max(vertex[axis] for vertex in vertices) for axis in range(3)]},
            {"bufferView": view, "byteOffset": 12, "componentType": 5121, "normalized": True,
             "count": len(vertices), "type": "VEC4"},
            {"bufferView": view + 1, "componentType": 5123, "count": len(indices), "type": "SCALAR"},
        ])
        model["nodes"].append({"name": name, "mesh": mesh})
        model["meshes"].append({"primitives": [{"attributes": {"POSITION": accessor, "COLOR_0": accessor + 1},
                                                  "indices": accessor + 2, "material": mesh}]})
        model["materials"].append({"alphaMode": "BLEND", "doubleSided": True,
                                   "extensions": {"KHR_materials_unlit": {}}})
    model["buffers"] = [{"byteLength": len(data)}]
    description = json.dumps(model, separators=(",", ":")).encode()
    description += b" " * (-len(description) % 4)
    return b"".join((struct.pack("<4sII", b"glTF", 2, 28 + len(description) + len(data)),
                     struct.pack("<I4s", len(description), b"JSON"), description,
                     struct.pack("<I4s", len(data), b"BIN\x00"), data))


if __name__ == "__main__":
    destination = Path(__file__).resolve().parents[1] / "app/src/main/assets/world/projection.glb"
    payload = build()
    destination.write_bytes(payload)
    print(f"{destination.name}: {len(payload):,} bytes")

"""Build the Filament floor cast and two movable contact occlusion patches."""

from math import exp, sqrt
from pathlib import Path
import json
import struct
import zlib


SIZE = 128
CAST_BOUNDS = (-1.30, 1.10, -1.44, 1.08)
FOOT_BOUNDS = (-0.5, 0.5, -0.5, 0.5)
DIAGONAL = 1 / sqrt(2)


def gaussian(x, z, center_x, center_z, across, along, *, diagonal=False):
    x -= center_x
    z -= center_z
    if diagonal:
        x, z = (x - z) * DIAGONAL, (x + z) * DIAGONAL
    return exp(-0.5 * ((x / across) ** 2 + (z / along) ** 2))


def cast_opacity(x, z):
    cast = 0.155 * gaussian(x, z, -0.40, -0.45, 0.23, 0.36, diagonal=True)
    cast_tip = 0.081 * gaussian(x, z, -0.72, -0.78, 0.20, 0.20, diagonal=True)
    return 1 - (1 - cast) * (1 - cast_tip)


def contact_opacity(x, z):
    heel = .69 * gaussian(x, z, 0, -.21, .15, .13)
    forefoot = .73 * gaussian(x, z, 0, .15, .19, .17)
    bounce = .17 * gaussian(x, z, 0, 0, .28, .34)
    return 1 - (1 - heel) * (1 - forefoot) * (1 - bounce)


def png_chunk(kind, contents):
    return (
        struct.pack(">I", len(contents))
        + kind + contents
        + struct.pack(">I", zlib.crc32(kind + contents))
    )


def shadow_texture(bounds, opacity):
    left, right, back, front = bounds
    raw = bytearray()
    for row in range(SIZE):
        v = row / (SIZE - 1)
        z = front + (back - front) * v
        raw.append(0)
        for column in range(SIZE):
            u = column / (SIZE - 1)
            x = left + (right - left) * u
            feather = min(min(u, 1 - u, v, 1 - v) * 12.0, 1.0)
            alpha = round(255 * opacity(x, z) * feather * feather * (3 - 2 * feather))
            raw.extend((255, 255, 255, alpha))
    header = struct.pack(">IIBBBBB", SIZE, SIZE, 8, 6, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", header)
        + png_chunk(b"IDAT", zlib.compress(raw, level=9))
        + png_chunk(b"IEND", b"")
    )


def glb(bounds, opacity, names):
    left, right, back, front = bounds
    vertices = b"".join(
        struct.pack("<8f", x, 0, z, 0, 1, 0, u, v)
        for x, z, u, v in (
            (left, front, 0, 0), (right, front, 1, 0),
            (right, back, 1, 1), (left, back, 0, 1),
        )
    )
    indices = struct.pack("<6H", 0, 1, 2, 0, 2, 3)
    texture = shadow_texture(bounds, opacity)
    texture_offset = len(vertices) + len(indices)
    model = {
        "asset": {"version": "2.0", "generator": "Prism Pod shadow generator"},
        "extensionsUsed": ["KHR_materials_unlit"],
        "scene": 0,
        "scenes": [{"nodes": list(range(len(names)))}],
        "nodes": [{"name": name, "mesh": i} for i, name in enumerate(names)],
        "meshes": [{"primitives": [{
            "attributes": {"POSITION": 0, "NORMAL": 1, "TEXCOORD_0": 2},
            "indices": 3, "material": i,
        }]} for i in range(len(names))],
        "materials": [{
            "name": f"{name} opacity",
            "alphaMode": "BLEND",
            "doubleSided": False,
            "pbrMetallicRoughness": {
                "baseColorFactor": [0.105, 0.100, 0.092, 1],
                "baseColorTexture": {"index": 0}, "metallicFactor": 0, "roughnessFactor": 1,
            },
            "extensions": {"KHR_materials_unlit": {}},
        } for name in names],
        "textures": [{"sampler": 0, "source": 0}],
        "samplers": [{"magFilter": 9729, "minFilter": 9729, "wrapS": 33071, "wrapT": 33071}],
        "images": [{"bufferView": 2, "mimeType": "image/png"}],
        "buffers": [{"byteLength": texture_offset + len(texture)}],
        "bufferViews": [
            {"buffer": 0, "byteOffset": 0, "byteLength": len(vertices), "byteStride": 32, "target": 34962},
            {"buffer": 0, "byteOffset": len(vertices), "byteLength": len(indices), "target": 34963},
            {"buffer": 0, "byteOffset": texture_offset, "byteLength": len(texture)},
        ],
        "accessors": [
            {"bufferView": 0, "byteOffset": 0, "componentType": 5126,
             "count": 4, "type": "VEC3", "min": [left, 0, back], "max": [right, 0, front]},
            {"bufferView": 0, "byteOffset": 12, "componentType": 5126, "count": 4, "type": "VEC3"},
            {"bufferView": 0, "byteOffset": 24, "componentType": 5126, "count": 4, "type": "VEC2"},
            {"bufferView": 1, "componentType": 5123, "count": 6, "type": "SCALAR", "min": [0], "max": [3]},
        ],
    }
    json_bytes = json.dumps(model, separators=(",", ":")).encode("utf-8")
    json_bytes += b" " * (-len(json_bytes) % 4)
    binary = vertices + indices + texture
    binary += b"\x00" * (-len(binary) % 4)
    return b"".join((
        struct.pack("<4sII", b"glTF", 2, 28 + len(json_bytes) + len(binary)),
        struct.pack("<I4s", len(json_bytes), b"JSON"), json_bytes,
        struct.pack("<I4s", len(binary), b"BIN\x00"), binary,
    ))


if __name__ == "__main__":
    world_assets = Path(__file__).resolve().parents[1] / "app/src/main/assets/world"
    world_assets.mkdir(parents=True, exist_ok=True)
    assets = (
        ("shadow.glb", CAST_BOUNDS, cast_opacity, ("Grounded soft shadow",)),
        ("contact-ao.glb", FOOT_BOUNDS, contact_opacity, ("ContactAOLeft", "ContactAORight")),
    )
    for filename, bounds, opacity, names in assets:
        output = world_assets / filename
        data = glb(bounds, opacity, names)
        output.write_bytes(data)
        print(f"{output}: {len(data):,} bytes")

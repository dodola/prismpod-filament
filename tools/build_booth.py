"""Build the white, open-sided-by-culling Filament exhibition room."""

import argparse
from dataclasses import dataclass
from math import cos, exp, sin, sqrt, tau
from pathlib import Path
import json
import struct


WIDTH = 3.50
DEPTH = 3.65
HEIGHT = 3.20
SUBDIVISIONS = 18
VERTEX_STRIDE = 24
AO_RADIUS = 0.86
PANEL_EXTENT = 3.0  # Extend the floor and ceiling past the open viewing side as the camera orbits.


def cosine_weighted_samples():
    """Equal-area samples on the tangent disk of a cosine-weighted hemisphere."""
    for ring in range(12):
        radius = sqrt((ring + 0.5) / 12)
        for sector in range(32):
            phi = (sector + 0.5) * tau / 32
            u, v = radius * cos(phi), radius * sin(phi)
            yield u > 0, 1 / abs(u), v > 0, 1 / abs(v)


AO_RAYS = tuple(cosine_weighted_samples())


@dataclass(frozen=True)
class Face:
    name: str
    center: tuple
    across: tuple
    up: tuple
    normal: tuple
    width: float
    height: float
    reflection: tuple


FACES = (
    Face("floor", (0, 0, 0), (1, 0, 0), (0, 0, -1), (0, 1, 0),
         WIDTH, DEPTH, (0.924, 0.917, 0.907)),
    Face("ceiling", (0, HEIGHT, 0), (1, 0, 0), (0, 0, 1), (0, -1, 0),
         WIDTH, DEPTH, (0.951, 0.946, 0.938)),
    Face("back", (0, HEIGHT / 2, -DEPTH / 2), (1, 0, 0), (0, 1, 0), (0, 0, 1),
         WIDTH, HEIGHT, (0.942, 0.940, 0.936)),
    Face("front", (0, HEIGHT / 2, DEPTH / 2), (-1, 0, 0), (0, 1, 0), (0, 0, -1),
         WIDTH, HEIGHT, (0.924, 0.924, 0.923)),
    Face("left", (-WIDTH / 2, HEIGHT / 2, 0), (0, 0, -1), (0, 1, 0), (1, 0, 0),
         DEPTH, HEIGHT, (0.954, 0.951, 0.944)),
    Face("right", (WIDTH / 2, HEIGHT / 2, 0), (0, 0, 1), (0, 1, 0), (-1, 0, 0),
         DEPTH, HEIGHT, (0.923, 0.927, 0.932)),
)


def corner_occlusion(face, u, v):
    # A cosine sample leaves the source plane. Only its nearest perpendicular
    # wall can occlude it within the radius, including where two walls meet.
    u_edges = [face.width * (0.5 + u), face.width * (0.5 - u)]
    v_edges = [face.height * (0.5 + v), face.height * (0.5 - v)]
    # The front is a viewing opening. Baking it as an occluder draws a
    # dark line across the floor where it continues towards the viewer.
    if face.across[2]:
        u_edges[int(face.across[2] > 0)] = float("inf")
    if face.up[2]:
        v_edges[int(face.up[2] > 0)] = float("inf")
    if min(*u_edges, *v_edges) >= AO_RADIUS:
        return 0.0
    occluded = 0.0
    for positive_u, inverse_u, positive_v, inverse_v in AO_RAYS:
        distance = min(u_edges[positive_u] * inverse_u, v_edges[positive_v] * inverse_v)
        if distance < AO_RADIUS:
            visibility = 1.0 - distance / AO_RADIUS
            occluded += visibility * sqrt(visibility)
    return occluded / len(AO_RAYS)


def surface_point(face, u, v):
    return tuple(center + across * u * face.width + up * v * face.height
                 for center, across, up in zip(face.center, face.across, face.up))


def probe_color(rgb, blocked_green, is_floor):
    fraction = min(1., blocked_green / max(.001, float(rgb[1])))
    alpha = round(fraction * 127) + (128 if is_floor else 0)
    return tuple(round(255 * min(1., float(c))) for c in rgb) + (alpha,)


def vertex_colors(face, u, v, point):
    x, y, z = point
    reflection = face.reflection
    if face.name == "floor":
        lamp = exp(-0.43 * ((x - 0.39) ** 2 + (z - 0.34) ** 2))
        irradiance = tuple(base + fill * lamp for base, fill in zip(reflection, (0.054, 0.048, 0.038)))
    elif face.name == "ceiling":
        irradiance = tuple(base + fill for base, fill in zip(reflection, (0.006, 0.009, 0.015)))
    else:
        lower = exp(-y / 0.72)
        wide_lamp = exp(-0.38 * ((x - 0.17) ** 2 + (y - 2.95) ** 2 + (z - 0.24) ** 2))
        bounce = (0.050 * lower + 0.017 * wide_lamp,
                  0.043 * lower + 0.020 * wide_lamp,
                  0.028 * lower + 0.026 * wide_lamp)
        irradiance = tuple(base + fill for base, fill in zip(reflection, bounce))
    ambient = 1.0 - .20 * corner_occlusion(face, u, v)
    occluded = tuple(round(255 * min(1.0, value * ambient)) for value in irradiance) + (255,)
    open_color = tuple(round(255 * min(1.0, value)) for value in irradiance) + (255,)
    return occluded, open_color


def room_buffers(prelit=False):
    vertices = bytearray()
    indices = bytearray()
    occluded = bytearray()
    open_colors = bytearray()
    probes = None
    if prelit:
        import numpy as np
        with np.load(Path(__file__).with_name("booth-studio-probes.npz")) as archive:
            probes = dict(archive)
    for face in FACES:
        start = len(vertices) // VERTEX_STRIDE
        coords = face_grid(face)
        row_length = len(coords)
        for j,v in enumerate(coords):
            for i,u in enumerate(coords):
                point = surface_point(face, u, v)
                su, sv = max(-.5, min(.5, u)), max(-.5, min(.5, v))
                sample = surface_point(face, su, sv)
                if prelit:
                    index = j * row_length + i
                    full, fill = probes[face.name+"_full"][index], probes[face.name+"_fill"][index]
                    shadow = max(0., float(full[1] - fill[1])) if face.name in {"floor","right","back"} else 0.
                    visibility = corner_occlusion(face, su, sv)
                    color = probe_color(full, shadow, face.name == "floor")
                    open_color = probe_color(full + (1. - full) * (.65 * visibility), shadow, face.name == "floor")
                else:
                    color, open_color = vertex_colors(face, su, sv, sample)
                vertices += struct.pack("<6f", *point, *face.normal)
                occluded.extend(color)
                open_colors.extend(open_color)

        for row in range(row_length - 1):
            for column in range(row_length - 1):
                a = start + row * row_length + column
                b = a + 1
                d = a + row_length
                c = d + 1
                indices += struct.pack("<6H", a, b, c, a, c, d)
    return vertices, indices, occluded, open_colors


def face_grid(face):
    grid = [s / SUBDIVISIONS - .5 for s in range(SUBDIVISIONS + 1)]
    if face.name in {"floor", "ceiling"}:
        return [-PANEL_EXTENT, -1.1, -.78, *grid, .78, 1.1, PANEL_EXTENT]
    return grid


def glb(prelit=False):
    vertices, indices, occluded, open_colors = room_buffers(prelit=prelit)
    return pack_room(vertices, indices, occluded, open_colors, prelit,
                     [-WIDTH * PANEL_EXTENT, 0, -DEPTH * PANEL_EXTENT],
                     [WIDTH * PANEL_EXTENT, HEIGHT, DEPTH * PANEL_EXTENT])


def pack_room(vertices, indices, occluded, open_colors, prelit, minimum, maximum):
    vertex_count = len(vertices) // VERTEX_STRIDE
    padding = b"\x00" * (-len(indices) % 4)
    binary = vertices + indices + padding + occluded + open_colors
    color_offset = len(vertices) + len(indices) + len(padding)
    model = {
        "asset": {"version": "2.0", "generator": "Prism Pod booth generator"},
        "scene": 0,
        "scenes": [{"nodes": [0, 1]}],
        "nodes": [{"name": "BoothOccluded", "mesh": 0}, {"name": "BoothOpen", "mesh": 1}],
        "meshes": [
            {"primitives": [{"attributes": {"POSITION": 0, "NORMAL": 1, "COLOR_0": color},
                             "indices": 4, "material": 0}]}
            for color in (2, 3)
        ],
        "materials": [{
            "name": "Matte white with baked bounce",
            "doubleSided": False,
            "pbrMetallicRoughness": {"metallicFactor": 0, "roughnessFactor": 0.96},
        }],
        "buffers": [{"byteLength": len(binary)}],
        "bufferViews": [
            {"buffer": 0, "byteOffset": 0, "byteLength": len(vertices),
             "byteStride": VERTEX_STRIDE, "target": 34962},
            {"buffer": 0, "byteOffset": len(vertices), "byteLength": len(indices), "target": 34963},
            {"buffer": 0, "byteOffset": color_offset, "byteLength": len(occluded), "target": 34962},
            {"buffer": 0, "byteOffset": color_offset + len(occluded), "byteLength": len(open_colors), "target": 34962},
        ],
        "accessors": [
            {"bufferView": 0, "byteOffset": 0, "componentType": 5126,
             "count": vertex_count, "type": "VEC3",
             "min": minimum, "max": maximum},
            {"bufferView": 0, "byteOffset": 12, "componentType": 5126,
             "count": vertex_count, "type": "VEC3"},
            {"bufferView": 2, "componentType": 5121, "count": vertex_count, "type": "VEC4", "normalized": True},
            {"bufferView": 3, "componentType": 5121, "count": vertex_count, "type": "VEC4", "normalized": True},
            {"bufferView": 1, "componentType": 5123, "count": len(indices) // 2, "type": "SCALAR",
             "min": [0], "max": [vertex_count - 1]},
        ],
    }
    if prelit:
        material = model["materials"][0]
        material["name"] = "White room with baked lighting"
        material["extensions"] = {"KHR_materials_unlit": {}}
        model["extensionsUsed"] = ["KHR_materials_unlit"]
    json_bytes = json.dumps(model, separators=(",", ":")).encode("utf-8")
    json_bytes += b" " * (-len(json_bytes) % 4)
    binary += b"\x00" * (-len(binary) % 4)
    return b"".join((
        struct.pack("<4sII", b"glTF", 2, 28 + len(json_bytes) + len(binary)),
        struct.pack("<I4s", len(json_bytes), b"JSON"), json_bytes,
        struct.pack("<I4s", len(binary), b"BIN\x00"), binary,
    ))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prelit", action="store_true", help="Use baked-only shade on all surfaces")
    options = parser.parse_args()
    filename = "booth-prelit.glb" if options.prelit else "booth.glb"
    output = Path(__file__).resolve().parents[1] / "app/src/main/assets/world" / filename
    output.parent.mkdir(parents=True, exist_ok=True)
    data = glb(prelit=options.prelit)
    output.write_bytes(data)
    print(f"{output}: {len(data):,} bytes")

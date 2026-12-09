"""Bake alternate mobile normals from the embedded normal maps of selected VRM materials."""

import argparse
from collections import defaultdict
from io import BytesIO
import json
from pathlib import Path
import struct

import numpy as np
from PIL import Image


def accessor(doc, binary, index):
    entry = doc["accessors"][index]
    view = doc["bufferViews"][entry["bufferView"]]
    components = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4}[entry["type"]]
    dtype = np.dtype({5121: "u1", 5123: "<u2", 5125: "<u4", 5126: "<f4"}[entry["componentType"]])
    stride = view.get("byteStride", components * dtype.itemsize)
    offset = entry.get("byteOffset", 0)
    if (view["buffer"] != 0 or "sparse" in entry or entry.get("normalized")
            or offset + (entry["count"] - 1) * stride + components * dtype.itemsize > view["byteLength"]):
        raise ValueError(f"Unsupported accessor {index}")
    return np.ndarray((entry["count"], components), dtype, binary,
                      view.get("byteOffset", 0) + offset, (stride, dtype.itemsize))


def unit(vectors):
    return vectors / np.maximum(np.linalg.norm(vectors, axis=1, keepdims=True), 1e-12)


def tangent_frame(positions, normals, uv, triangles):
    a, b, c = triangles.T
    e1, e2 = positions[b] - positions[a], positions[c] - positions[a]
    d1, d2 = uv[b] - uv[a], uv[c] - uv[a]
    determinant = d1[:, 0] * d2[:, 1] - d1[:, 1] * d2[:, 0]
    handed = np.sign(determinant)[:, None]
    tangent = unit(e1 * d2[:, 1:2] - e2 * d1[:, 1:2]) * handed
    bitangent = unit(e2 * d1[:, 0:1] - e1 * d2[:, 0:1]) * handed
    ts, bs = np.zeros_like(positions), np.zeros_like(positions)
    for i, j, k in ((a, b, c), (b, c, a), (c, a, b)):
        sides = unit(positions[j] - positions[i]) * unit(positions[k] - positions[i])
        angle = np.arccos(np.clip(sides.sum(axis=1), -1, 1))[:, None]
        np.add.at(ts, i, tangent * angle)
        np.add.at(bs, i, bitangent * angle)
    ts = unit(ts - normals * (normals * ts).sum(axis=1, keepdims=True))
    bs = np.cross(normals, ts) * np.sign((np.cross(normals, ts) * bs).sum(axis=1, keepdims=True))
    return ts, bs


def sample_normals(doc, binary, texture_id, uv):
    texture = doc["textures"][texture_id]
    info = doc["images"][texture["source"]]
    view = doc["bufferViews"][info["bufferView"]]
    start = view.get("byteOffset", 0)
    with Image.open(BytesIO(binary[start:start + view["byteLength"]])) as im:
        image = np.asarray(im.convert("RGB"))
    sampler = doc["samplers"][texture["sampler"]] if "sampler" in texture else {}

    def wrap(index, size, mode):
        if mode == 33071:
            return np.clip(index, 0, size - 1)
        if mode == 33648:
            index = index % (size * 2)
            return np.minimum(index, 2 * size - 1 - index)
        return index % size

    height, width = image.shape[:2]
    point = uv * [width, height] - .5
    pixel = np.floor(point).astype(np.int64)
    fx, fy = (point - pixel).T
    value = np.zeros((len(uv), 3))
    for dx, wx in ((0, 1 - fx), (1, fx)):
        for dy, wy in ((0, 1 - fy), (1, fy)):
            x = wrap(pixel[:, 0] + dx, width, sampler.get("wrapS", 10497))
            y = wrap(pixel[:, 1] + dy, height, sampler.get("wrapT", 10497))
            value += image[y, x] * (wx * wy)[:, None]
    return value / 127.5 - 1


def bake(source, destination, selected):
    if source.resolve() == destination.resolve():
        raise ValueError("Choose a separate output VRM")
    raw = source.read_bytes()
    magic, version, size, js, kind = struct.unpack_from("<4sIII4s", raw)
    length, binary_kind = struct.unpack_from("<I4s", raw, 20 + js)
    if (magic, version, size, kind, binary_kind, 28 + js + length) != (
            b"glTF", 2, len(raw), b"JSON", b"BIN\x00", len(raw)):
        raise ValueError("Expected a GLB 2.0 with one embedded buffer")
    doc = json.loads(raw[20:20 + js])
    binary = raw[28 + js:]
    output = bytearray(binary)
    groups = defaultdict(list)
    found = set()
    for mesh in doc["meshes"]:
        for prim in mesh["primitives"]:
            material = doc["materials"][prim["material"]]
            if material["name"] not in selected:
                continue
            normal = material["normalTexture"]
            if (prim.get("mode", 4) != 4 or prim.get("targets") or normal.get("texCoord", 0) != 0
                    or normal.get("extensions") or "_PRISM_NORMAL" in prim["attributes"]):
                raise ValueError(f"Unsupported primitive for {material['name']}")
            attr = prim["attributes"]
            key = (attr["POSITION"], attr["NORMAL"], attr["TEXCOORD_0"], attr.get("TANGENT"),
                   normal["index"], normal.get("scale", 1.0))
            groups[key].append(prim)
            found.add(material["name"])
    if found != selected:
        raise ValueError(f"Missing materials {selected - found}")
    for (pos, norm, texcoord, tang, image, scale), primitives in groups.items():
        positions = accessor(doc, binary, pos).astype(float)
        normals = unit(accessor(doc, binary, norm).astype(float))
        uv = accessor(doc, binary, texcoord).astype(float)
        if tang is None:
            indices = np.concatenate([accessor(doc, binary, p["indices"]).reshape(-1, 3) for p in primitives])
            t, b = tangent_frame(positions, normals, uv, indices)
        else:
            authored = accessor(doc, binary, tang)
            t = authored[:, :3]
            b = np.cross(normals, t) * authored[:, 3:4]
        detail = sample_normals(doc, binary, image, uv)
        perturbed = unit(normals * detail[:, 2:3] + scale * (t * detail[:, 0:1] + b * detail[:, 1:2]))
        invalid = (np.linalg.norm(perturbed, axis=1) < .5) | (np.linalg.norm(t, axis=1) < .5)
        perturbed[invalid] = normals[invalid]
        if not np.isfinite(perturbed).all():
            raise ValueError("Non-finite normals")
        encoded = perturbed.astype("<f4").tobytes()
        output.extend(b"\x00" * (-len(output) % 4))
        view = len(doc["bufferViews"])
        doc["bufferViews"].append({"buffer": 0, "byteOffset": len(output), "byteLength": len(encoded), "target": 34962})
        output.extend(encoded)
        index = len(doc["accessors"])
        doc["accessors"].append({"bufferView": view, "componentType": 5126, "count": len(normals), "type": "VEC3"})
        for prim in primitives:
            prim["attributes"]["_PRISM_NORMAL"] = index
        print(f"{len(normals):,} alternate normals for {len(primitives)} primitives")
    doc["buffers"][0]["byteLength"] = len(output)
    header = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    destination.write_bytes(struct.pack("<4sIII4s", b"glTF", 2, 28 + len(header) + len(output), len(header), b"JSON")
                            + header + struct.pack("<I4s", len(output), b"BIN\x00") + output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--material", required=True, action="append")
    args = parser.parse_args()
    bake(args.input, args.output, set(args.material))

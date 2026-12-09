"""Build optional mobile draw lists for the bundled Raki VRM, keeping its authored primitives."""
import argparse
import copy
import io
import json
from pathlib import Path
import struct
import tempfile

import numpy as np
from PIL import Image

from bake_studio_normals import accessor


def classify(uv, alpha):
    height, width = alpha.shape
    if not np.isfinite(uv).all():
        raise ValueError("Expected finite UVs")
    # Include both bilinear neighbors and two extra texels for half-precision UV rounding.
    low = np.floor(uv.min(axis=1) * [width, height] - .5).astype(np.int64) - 2
    high = np.ceil(uv.max(axis=1) * [width, height] - .5).astype(np.int64) + 2
    inside = ((low >= 0) & (high < [width, height])).all(axis=1)
    x, y = np.clip(low, 0, [width - 1, height - 1]).T
    right, bottom = np.clip(high, 0, [width - 1, height - 1]).T + 1

    def uniform(value):
        sums = (alpha != value).cumsum(0, dtype=np.int32).cumsum(1, dtype=np.int32)
        sums = np.pad(sums, ((1, 0), (1, 0)))
        return inside & (sums[bottom, right] - sums[y, right] - sums[bottom, x] + sums[y, x] == 0)

    return uniform(255), uniform(0)


def build(source, destination):
    if source.resolve() == destination.resolve():
        raise ValueError("Choose a different output file")
    raw = source.read_bytes()
    magic, version, length, header_size, kind = struct.unpack_from("<4sIII4s", raw)
    bin_size, bin_kind = struct.unpack_from("<I4s", raw, 20 + header_size)
    if (magic, version, length, kind, bin_kind, 28 + header_size + bin_size) != (
            b"glTF", 2, len(raw), b"JSON", b"BIN\0", len(raw)):
        raise ValueError("Expected a GLB 2.0 with one embedded buffer")
    doc = json.loads(raw[20:20 + header_size])
    original = raw[28 + header_size:]
    vrm = doc["extensions"]["VRM"]
    if (len(doc["buffers"]) != 1 or "uri" in doc["buffers"][0] or vrm["meta"]["title"] != "Raki Kazuki"
            or doc.get("animations") or any(g.get("materialValues") for g in vrm["blendShapeMaster"]["blendShapeGroups"])):
        raise ValueError("Expected the bundled Raki meshes and static material opacity")
    binary = bytearray(original)
    materials = doc["materials"]
    properties = vrm["materialProperties"]
    opaque = {}
    alpha_cache = {}

    def atlas(material):
        pbr = material["pbrMetallicRoughness"]
        base = pbr["baseColorTexture"]
        texture = doc["textures"][base["index"]]
        sampler = doc["samplers"][texture["sampler"]]
        if (base.get("texCoord", 0) != 0 or base.get("extensions") or pbr.get("baseColorFactor", [1]*4)[3] != 1
                or material.get("alphaCutoff", .5) != .5 or sampler.get("minFilter") != 9729
                or sampler.get("magFilter") != 9729):
            raise ValueError("Expected untransformed UV0 and bilinear filtering without mipmaps")
        image = texture["source"]
        if image not in alpha_cache:
            view = doc["bufferViews"][doc["images"][image]["bufferView"]]
            start = view.get("byteOffset", 0)
            with Image.open(io.BytesIO(original[start:start + view["byteLength"]])) as pixels:
                if max(pixels.size) > 1024:
                    raise ValueError("An alpha atlas would be resized on the device")
                alpha_cache[image] = np.asarray(pixels.convert("RGBA"))[:, :, 3]
        return alpha_cache[image]

    def add_indices(values, source_accessor):
        binary.extend(b"\0" * (-len(binary) % 4))
        payload = values.tobytes()
        view = {"buffer": 0, "target": 34963, "byteOffset": len(binary), "byteLength": len(payload)}
        binary.extend(payload)
        entry = {"componentType": doc["accessors"][source_accessor]["componentType"], "type": "SCALAR",
                 "count": values.size, "min": [int(values.min())], "max": [int(values.max())],
                 "bufferView": len(doc["bufferViews"])}
        doc["bufferViews"].append(view)
        doc["accessors"].append(entry)
        return len(doc["accessors"]) - 1

    def opaque_slot(slot):
        if slot not in opaque:
            opaque[slot] = len(materials)
            variant = copy.deepcopy(materials[slot])
            variant["alphaMode"] = "OPAQUE"
            variant.pop("alphaCutoff", None)
            materials.append(variant)
            prop = copy.deepcopy(properties[slot])
            prop["floatProperties"]["_BlendMode"] = 0
            prop.get("keywordMap", {}).pop("_ALPHATEST_ON", None)
            properties.append(prop)
        return opaque[slot]

    totals = [0, 0]
    for mesh in doc["meshes"]:
        if "prismStudioPrimitives" in mesh.get("extras", {}):
            raise ValueError("Source already contains mobile draw lists")
        draws = []
        changed = False
        for prim in mesh["primitives"]:
            slot = prim["material"]
            material = materials[slot]
            if material.get("alphaMode") != "MASK" or prim.get("targets"):
                draws.append(prim)
                continue
            attrs = prim["attributes"]
            if prim.get("mode", 4) != 4 or "COLOR_0" in attrs:
                raise ValueError("Expected indexed triangles with constant vertex alpha")
            indices = accessor(doc, original, prim["indices"]).reshape(-1, 3)
            uv = accessor(doc, original, attrs["TEXCOORD_0"])[indices]
            solid, clear = classify(uv, atlas(material))
            # Splitting smaller body and dress draws cost more GPU time in device measurements.
            if material["name"] != "Raki_Hair_Back":
                solid[:] = False
            if not solid.any() and clear.sum() < 100:
                draws.append(prim)
                continue
            changed = True
            for mask, is_solid in ((solid, True), (~(solid | clear), False)):
                if mask.any():
                    draw = dict(prim, indices=add_indices(indices[mask], prim["indices"]))
                    if is_solid:
                        draw["material"] = opaque_slot(slot)
                    draws.append(draw)
            totals[0] += int(solid.sum())
            totals[1] += int(clear.sum())
        if changed:
            mesh.setdefault("extras", {})["prismStudioPrimitives"] = draws
    if not all(totals):
        raise ValueError("No suitable opaque hair or transparent triangles found")
    doc["buffers"][0]["byteLength"] = len(binary)
    binary.extend(b"\0" * (-len(binary) % 4))
    header = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    with tempfile.TemporaryDirectory(dir=destination.parent) as scratch:
        staged = Path(scratch) / destination.name
        with staged.open("wb") as out:
            out.write(struct.pack("<4sIII4s", b"glTF", 2, 28 + len(header) + len(binary), len(header), b"JSON"))
            out.write(header)
            out.write(struct.pack("<I4s", len(binary), b"BIN\0"))
            out.write(binary)
        staged.replace(destination)
    print(f"Mobile draw lists: {totals[0]:,} opaque hair triangles, {totals[1]:,} fully transparent triangles omitted")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    build(args.source, args.destination)

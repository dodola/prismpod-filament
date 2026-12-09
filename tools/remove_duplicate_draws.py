"""Drop explicitly paired, identical opaque draws in a bundled VRM 0.x model."""

import argparse
import json
from pathlib import Path
import struct
from tempfile import TemporaryDirectory

import numpy as np

from bake_studio_normals import accessor


def without(record, *keys):
    return {key: value for key, value in record.items() if key not in keys}


def remove_draws(source, destination, pairs):
    if source.resolve() == destination.resolve():
        raise ValueError("Choose a separate output VRM")
    raw = source.read_bytes()
    magic, version, size, length, kind = struct.unpack_from("<4sIII4s", raw)
    bin_length, bin_kind = struct.unpack_from("<I4s", raw, 20 + length)
    if (magic, version, size, kind, bin_kind, 28 + length + bin_length) != (
            b"glTF", 2, len(raw), b"JSON", b"BIN\0", len(raw)):
        raise ValueError("Expected a GLB 2.0 with one embedded buffer")
    doc = json.loads(raw[20:20 + length])
    binary = raw[28 + length:]
    legacy = doc["extensions"]["VRM"]
    bindings = {binding["materialName"] for group in legacy["blendShapeMaster"]["blendShapeGroups"]
                for binding in group.get("materialValues", [])}
    if "KHR_animation_pointer" in doc.get("extensionsUsed", []):
        raise ValueError("Material animation pointers need to be resolved before merging draws")
    for keep, omit in pairs:
        if keep == omit or keep in bindings or omit in bindings:
            raise ValueError(f"Expected two distinct, independently unanimated materials: {keep}, {omit}")
        matches = {}
        for mesh_index, mesh in enumerate(doc["meshes"]):
            for draw in mesh["primitives"]:
                name = doc["materials"][draw["material"]]["name"]
                if name in (keep, omit):
                    if name in matches:
                        raise ValueError(f"{name} is used by more than one draw")
                    matches[name] = mesh_index, draw
        if len(matches) != 2:
            raise ValueError(f"Missing draw for {keep} or {omit}")
        mesh_index, first = matches[keep]
        other_mesh, second = matches[omit]
        if (mesh_index != other_mesh or first.get("extensions") or first.get("mode", 4) != 4
                or without(first, "indices", "material") != without(second, "indices", "material")):
            raise ValueError(f"Different geometry or vertex streams: {keep}, {omit}")
        a, b = first["material"], second["material"]
        material, properties = doc["materials"][a], legacy["materialProperties"][a]
        if (material.get("alphaMode", "OPAQUE") != "OPAQUE" or properties["shader"] != "VRM/MToon"
                or properties["floatProperties"].get("_BlendMode") != 0
                or without(material, "name") != without(doc["materials"][b], "name")
                or without(properties, "name") != without(legacy["materialProperties"][b], "name")):
            raise ValueError(f"Materials differ or blend with the framebuffer: {keep}, {omit}")
        indices = accessor(doc, binary, first["indices"])
        if not np.array_equal(indices, accessor(doc, binary, second["indices"])):
            raise ValueError(f"Different triangle indices or winding: {keep}, {omit}")
        doc["meshes"][mesh_index]["primitives"].remove(second)
        print(f"{omit}: removed one duplicate draw ({len(indices) // 3:,} triangles)")
    header = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    chunks = raw[20 + length:]
    prefix = struct.pack("<4sIII4s", b"glTF", 2, 20 + len(header) + len(chunks), len(header), b"JSON")
    with TemporaryDirectory(dir=destination.parent) as temporary:
        staged = Path(temporary) / destination.name
        with staged.open("wb") as stream:
            stream.write(prefix)
            stream.write(header)
            stream.write(chunks)
        staged.replace(destination)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--pair", nargs=2, action="append", required=True, metavar=("KEEP", "OMIT"))
    args = parser.parse_args()
    remove_draws(args.input, args.output, args.pair)

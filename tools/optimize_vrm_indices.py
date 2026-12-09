"""Reorder the index and vertex buffers of selected opaque or masked VRM meshes."""

import argparse
from collections import Counter, OrderedDict
import ctypes
import json
from pathlib import Path
import struct

GLB = 0x46546C67
JSON_CHUNK = 0x4E4F534A
BIN_CHUNK = 0x004E4942
INDEX_FORMAT = {5121: "B", 5123: "H", 5125: "I"}
COMPONENT_SIZE = {5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4}
ELEMENT_WIDTH = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4}


def index_misses(indices, limit=32):
    cache = OrderedDict()
    misses = 0
    for index in indices:
        if index not in cache:
            misses += 1
        cache[index] = True
        cache.move_to_end(index)
        if len(cache) > limit:
            cache.popitem(last=False)
    return misses


def exclusive_span(doc, index, bin_size, used_views):
    accessor = doc["accessors"][index]
    view_id = accessor["bufferView"]
    view = doc["bufferViews"][view_id]
    if (accessor.get("sparse") or view.get("buffer") != 0 or view.get("byteStride")
            or used_views[view_id] != 1 or view.get("extensions") or accessor["count"] <= 0):
        raise ValueError(f"Accessor {index} is not an exclusive packed stream")
    element_bytes = COMPONENT_SIZE[accessor["componentType"]] * ELEMENT_WIDTH[accessor["type"]]
    local_offset = accessor.get("byteOffset", 0)
    start = view.get("byteOffset", 0) + local_offset
    length = accessor["count"] * element_bytes
    if local_offset < 0 or start < 0 or start + length > bin_size or local_offset + length > view["byteLength"]:
        raise ValueError(f"Accessor {index} is outside its buffer view")
    for other, span in enumerate(doc["bufferViews"]):
        if other != view_id and span.get("buffer") == 0:
            begin = span.get("byteOffset", 0)
            if begin < start + length and begin + span["byteLength"] > start:
                raise ValueError(f"Accessor {index} overlaps buffer view {other}")
    return start, element_bytes


def vertex_owners(doc, primitives):
    owners = Counter()
    for primitive in primitives:
        owners.update(primitive["attributes"].values())
        owners.update(target_index for target in primitive.get("targets", []) for target_index in target.values())
    owners.update(p["indices"] for p in primitives if "indices" in p)
    owners.update(s["inverseBindMatrices"] for s in doc.get("skins", []) if "inverseBindMatrices" in s)
    for animation in doc.get("animations", []):
        for sampler in animation["samplers"]:
            owners.update((sampler["input"], sampler["output"]))
    return owners


def reorder_vertices(raw, doc, primitive, indices, vertices, bin_start, bin_size, used_views, owners):
    if primitive.get("targets"):
        raise ValueError("Vertex fetch reordering requires a primitive without morph targets")
    order = tuple(dict.fromkeys(indices))
    if len(order) != vertices:
        raise ValueError("Vertex fetch reordering requires every vertex to be referenced")
    remap = {old: updated for updated, old in enumerate(order)}
    for index in primitive["attributes"].values():
        if owners[index] != 1 or doc["accessors"][index]["count"] != vertices:
            raise ValueError(f"Accessor {index} is shared or uses a different vertex count")
        start, stride = exclusive_span(doc, index, bin_size, used_views)
        start += bin_start
        source = memoryview(bytes(raw[start:start + vertices * stride]))
        raw[start:start + vertices * stride] = b"".join(
            source[v * stride:(v + 1) * stride] for v in order
        )
    return tuple(remap[v] for v in indices)


def optimize(input_file, output_file, library, materials, vertex_fetch):
    if input_file.resolve() == output_file.resolve():
        raise ValueError("Choose a separate optimized output path")
    raw = bytearray(input_file.read_bytes())
    magic, version, size, json_size, json_type = struct.unpack_from("<5I", raw)
    if (magic, version, size, json_type) != (GLB, 2, len(raw), JSON_CHUNK):
        raise ValueError("Expected a glTF 2.0 binary file")
    doc = json.loads(raw[20:20 + json_size])
    bin_size, bin_type = struct.unpack_from("<2I", raw, 20 + json_size)
    offset = 28 + json_size
    if bin_type != BIN_CHUNK or offset + bin_size != len(raw):
        raise ValueError("Expected one embedded buffer")
    function = ctypes.CDLL(str(library.resolve())).meshopt_optimizeVertexCache
    pointer = ctypes.POINTER(ctypes.c_uint)
    function.argtypes = [pointer, pointer, ctypes.c_size_t, ctypes.c_size_t]
    function.restype = None
    primitives = [p for mesh in doc["meshes"] for p in mesh["primitives"]]
    owners = vertex_owners(doc, primitives)
    used_views = Counter(a.get("bufferView") for a in doc["accessors"])
    modified = set()
    for primitive in primitives:
        if "material" not in primitive:
            continue
        material = doc["materials"][primitive["material"]]
        name = material.get("name", "")
        if name not in materials:
            continue
        index = primitive.get("indices")
        if (index is None or owners[index] != 1 or primitive.get("mode", 4) != 4
                or material.get("alphaMode", "OPAQUE") not in {"OPAQUE", "MASK"}
                or "KHR_draco_mesh_compression" in primitive.get("extensions", {})):
            raise ValueError(f"{name} is not an exclusive, indexed opaque or masked triangle list")
        accessor = doc["accessors"][index]
        count = accessor["count"]
        if accessor["type"] != "SCALAR" or count % 3:
            raise ValueError(f"{name} indices are not a triangle list")
        start, _ = exclusive_span(doc, index, bin_size, used_views)
        layout = struct.Struct("<" + str(count) + INDEX_FORMAT[accessor["componentType"]])
        indices = layout.unpack_from(raw, offset + start)
        vertices = doc["accessors"][primitive["attributes"]["POSITION"]]["count"]
        if max(indices) >= vertices:
            raise ValueError(f"{name} references a missing vertex")
        sequence = ctypes.c_uint * len(indices)
        ordered = sequence()
        function(ordered, sequence(*indices), len(indices), vertices)
        optimized = tuple(ordered)
        old_triangles = Counter(zip(indices[::3], indices[1::3], indices[2::3]))
        new_triangles = Counter(zip(optimized[::3], optimized[1::3], optimized[2::3]))
        if old_triangles != new_triangles:
            raise RuntimeError(f"{name} triangle topology or winding changed")
        print(f"{name}: {len(indices)//3} triangles, {vertices} vertices, "
              f"LRU32 misses {index_misses(indices)} -> {index_misses(optimized)}")
        if vertex_fetch:
            optimized = reorder_vertices(raw, doc, primitive, optimized, vertices, offset,
                                         bin_size, used_views, owners)
        layout.pack_into(raw, offset + start, *optimized)
        modified.add(name)
    if modified != set(materials):
        raise ValueError(f"Materials not found: {sorted(set(materials) - modified)}")
    output_file.write_bytes(raw)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("library", type=Path, help="Host meshoptimizer shared library")
    parser.add_argument("--material", required=True, action="append")
    parser.add_argument("--vertex-fetch", action="store_true")
    args = parser.parse_args()
    optimize(args.input, args.output, args.library, args.material, args.vertex_fetch)


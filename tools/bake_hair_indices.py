"""Append the two reduced opaque draw lists to a freshly baked hair visibility file.

Run after bake_hair_visibility.py. Requires NumPy and a host meshoptimizer 0.25
shared library. All skin, morph, normal, UV, and vertex streams stay in the VRM.
"""
import argparse
import ctypes
import json
from pathlib import Path
import struct

import numpy as np
from bake_studio_normals import accessor


def read_layout(blob, model_size):
    if blob[:4] != b"HFV1":
        raise ValueError("Expected hair visibility data from bake_hair_visibility.py")
    offset = 8
    match = {}
    for _ in range(struct.unpack_from("<I", blob, 4)[0]):
        size, streams = struct.unpack_from("<II", blob, offset)
        offset += 8
        for _ in range(streams):
            position, count = struct.unpack_from("<II", blob, offset)
            offset += 8
            if size == model_size:
                match[position] = np.frombuffer(blob, np.uint8, count * 4, offset).reshape(count, 4) / 255.
            offset += count * 4
    if not match or offset != len(blob):
        raise ValueError("Use the original visibility bake for this bundled VRM")
    return match


def compile_indices(vrm, visibility, library):
    raw = vrm.read_bytes()
    json_size = struct.unpack_from("<I", raw, 12)[0]
    doc = json.loads(raw[20:20 + json_size])
    binary = raw[28 + json_size:]
    access = read_layout(visibility, len(raw))
    lib = ctypes.CDLL(str(library.resolve()))
    ptr = ctypes.c_void_p
    size = ctypes.c_size_t
    scalar = ctypes.c_float
    simplify = lib.meshopt_simplifyWithAttributes
    simplify.restype = size
    simplify.argtypes = [ptr, ptr, size, ptr, size, size, ptr, size, ptr, size,
                         ptr, size, scalar, ctypes.c_uint, ctypes.POINTER(scalar)]
    optimize = lib.meshopt_optimizeVertexCache
    optimize.restype = None
    optimize.argtypes = [ptr, ptr, size, size]
    draws = []
    for mesh in doc["meshes"]:
        for draw in mesh.get("extras", {}).get("prismStudioPrimitives", []):
            mat = doc["materials"][draw["material"]]
            if mat["name"].lower() != "raki_hair_back" or mat.get("alphaMode", "OPAQUE") != "OPAQUE":
                continue
            attrs = draw["attributes"]
            position = attrs["POSITION"]
            def values(attribute):
                return accessor(doc, binary, attribute)
            geometry = np.ascontiguousarray(values(position), dtype="<f4")
            original = np.ascontiguousarray(values(draw["indices"]).ravel(), dtype="<u4")
            if len(geometry) > 65536 or original.max() >= len(geometry):
                raise ValueError("Hair draw exceeds its vertex or uint16 index range")
            channels = [values(attrs.get("_PRISM_NORMAL", attrs["NORMAL"])),
                        values(attrs["TEXCOORD_0"]), access[position][:, :2]]
            weights = [.025] * 3 + [.12, .12, .018, .018]
            locked = np.zeros(len(geometry), np.uint8)
            if "JOINTS_0" in attrs:
                joints = values(attrs["JOINTS_0"])
                skin = values(attrs["WEIGHTS_0"])
                unique = np.unique(joints[skin > 0])
                # meshoptimizer supports 32 attributes. Lock vertices with rarer joints.
                if len(unique) > 25:
                    totals = {j: skin[joints == j].sum() for j in unique}
                    unique = sorted(unique, key=totals.get, reverse=True)[:25]
                    locked[(~np.isin(joints, unique) & (skin > .001)).any(1)] = 1
                channels.append(np.stack([((joints == j) * skin).sum(1) for j in unique], axis=1))
                weights.extend([.4] * len(unique))
            features = np.ascontiguousarray(np.column_stack(channels), dtype="<f4")
            scales = np.array(weights, "<f4")
            reduced = np.empty_like(original)
            error = scalar()
            target = int(.38 * len(original) / 3) * 3
            # LockBorder | Sparse | ErrorAbsolute. Alpha-tested silhouettes keep their own indices.
            count = simplify(reduced.ctypes.data, original.ctypes.data, len(original), geometry.ctypes.data,
                             len(geometry), geometry.strides[0], features.ctypes.data, features.strides[0],
                             scales.ctypes.data, len(scales), locked.ctypes.data, target, .003, 7, ctypes.byref(error))
            cache_order = np.empty(count, "<u4")
            optimize(cache_order.ctypes.data, reduced.ctypes.data, count, len(geometry))
            indices = cache_order.astype("<u2").tobytes()
            draws.append(struct.pack("<II", draw["indices"], count) + indices + bytes(-len(indices) % 4))
            print(f"{mesh['name']}: {len(original)//3} -> {count//3} triangles; error {error.value:.6f}")
    if not draws:
        raise ValueError("No opaque studio hair interiors in this VRM")
    return b"HFI1" + struct.pack("<II", len(raw), len(draws)) + b"".join(draws)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundled_vrm", type=Path)
    parser.add_argument("visibility", type=Path)
    parser.add_argument("library", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    source = args.visibility.read_bytes()
    result = source + compile_indices(args.bundled_vrm, source, args.library)
    args.output.write_bytes(result)

"""Draw the triangles fully weighted to the VRM head as a rigid child of that joint."""

import argparse
from collections import Counter
import copy
import json
from pathlib import Path
import struct

import numpy as np

from bake_studio_normals import accessor
from optimize_vrm_indices import exclusive_span, vertex_owners


def extract(source, destination, material_name):
    if source.resolve() == destination.resolve():
        raise ValueError("Choose a separate output VRM")
    raw = source.read_bytes()
    magic, version, size, header_size, kind = struct.unpack_from("<4sIII4s", raw)
    binary_size, binary_kind = struct.unpack_from("<I4s", raw, 20 + header_size)
    if (magic, version, size, kind, binary_kind, 28 + header_size + binary_size) != (
            b"glTF", 2, len(raw), b"JSON", b"BIN\0", len(raw)):
        raise ValueError("Expected a GLB 2.0 with one embedded buffer")
    doc = json.loads(raw[20:20 + header_size])
    binary = raw[28 + header_size:]
    views = doc["bufferViews"]
    payloads = [binary[v.get("byteOffset", 0):v.get("byteOffset", 0) + v["byteLength"]] for v in views]
    primitives = [p for mesh in doc["meshes"] for p in mesh["primitives"]]
    owners = vertex_owners(doc, primitives)
    view_users = Counter(a.get("bufferView") for a in doc["accessors"])
    nodes = doc["nodes"]
    head = next(b["node"] for b in doc["extensions"]["VRM"]["humanoid"]["humanBones"] if b["bone"] == "head")
    matches = [(i, p) for i, mesh in enumerate(doc["meshes"]) for p in mesh["primitives"]
               if doc["materials"][p["material"]]["name"] == material_name]
    if len(matches) != 1:
        raise ValueError("Choose one opaque or masked hair primitive")
    mesh_index, prim = matches[0]
    mesh_nodes = [node for node in nodes if node.get("mesh") == mesh_index]
    if (len(mesh_nodes) != 1 or prim.get("targets") or prim.get("extensions") or prim.get("mode", 4) != 4
            or doc["materials"][prim["material"]].get("alphaMode", "OPAQUE") == "BLEND"):
        raise ValueError("This split requires one opaque or masked, non-morphing, skinned mesh instance")
    skin = doc["skins"][mesh_nodes[0]["skin"]]
    head_slot = skin["joints"].index(head)
    bind = doc["accessors"][skin["inverseBindMatrices"]]
    view = views[bind["bufferView"]]
    if bind["type"] != "MAT4" or bind["componentType"] != 5126 or "sparse" in bind or bind["count"] <= head_slot:
        raise ValueError("Expected float inverse bind matrices")
    offset = bind.get("byteOffset", 0) + head_slot * view.get("byteStride", 64)
    inverse_bind = np.frombuffer(payloads[bind["bufferView"]], "<f4", 16, offset)
    matrix = inverse_bind.reshape(4, 4).T
    if not (np.isfinite(matrix).all() and np.allclose(matrix[3], [0, 0, 0, 1])
            and np.allclose(matrix[:3,:3].T @ matrix[:3,:3], np.eye(3), atol=1e-5)
            and np.linalg.det(matrix[:3,:3]) > 0):
        raise ValueError("Expected a rigid inverse bind transform")

    attributes = prim["attributes"]
    if any(k.startswith(("WEIGHTS_", "JOINTS_")) and not k.endswith("_0") for k in attributes):
        raise ValueError("Multiple skin weight sets are unsupported")
    for idx in (*attributes.values(), prim["indices"]):
        if owners[idx] != 1:
            raise ValueError("Selected primitive shares an accessor with another object")
        exclusive_span(doc, idx, binary_size, view_users)
    streams = {k: accessor(doc, binary, i) for k, i in attributes.items()}
    weights, joints = streams["WEIGHTS_0"], streams["JOINTS_0"]
    if not np.isfinite(weights).all() or np.any(weights < 0) or np.any(weights.sum(axis=1) == 0):
        raise ValueError("Invalid skin weights")
    head_only = np.all((weights == 0) | (joints == head_slot), axis=1)
    triangles = accessor(doc, binary, prim["indices"]).reshape(-1, 3)
    rigid = head_only[triangles].all(1)
    if not np.any(rigid) or np.all(rigid):
        raise ValueError("Expected both rigid and deforming triangles")

    def store(index, values, append):
        entry = copy.deepcopy(doc["accessors"][index])
        old_view = entry["bufferView"]
        blob = values.tobytes()
        entry["count"] = len(values)
        entry.pop("byteOffset", None)
        for key, fn in (("min", np.min), ("max", np.max)):
            if key in entry:
                entry[key] = fn(values, axis=0).tolist()
        if append:
            entry["bufferView"] = len(views)
            views.append(dict(views[old_view]))
            payloads.append(blob)
            doc["accessors"].append(entry)
            return len(doc["accessors"]) - 1
        payloads[old_view] = blob
        doc["accessors"][index] = entry
        return index

    rigid_part = copy.deepcopy(prim)
    for mask, part, append in ((rigid, rigid_part, True), (~rigid, prim, False)):
        original = triangles[mask]
        used, inverse = np.unique(original.ravel(), return_inverse=True)
        indices = inverse.astype(triangles.dtype).reshape(-1, 1)
        assert np.array_equal(used[indices.reshape(-1, 3)], original)
        part["indices"] = store(prim["indices"], indices, append)
        part["attributes"] = {
            key: store(index, streams[key][used], append) for key, index in attributes.items()
            if not (append and key in {"JOINTS_0", "WEIGHTS_0"})}

    rigid_mesh = len(doc["meshes"])
    doc["meshes"].append({"name": "Head-attached surface", "primitives": [rigid_part]})
    nodes[head].setdefault("children", []).append(len(nodes))
    nodes.append({"name": "Head-attached surface", "mesh": rigid_mesh, "matrix": inverse_bind.tolist()})
    first_person = doc["extensions"]["VRM"].get("firstPerson", {}).get("meshAnnotations", [])
    first_person.extend(dict(item, mesh=rigid_mesh) for item in list(first_person) if item.get("mesh") == mesh_index)

    output = bytearray()
    for v, blob in zip(views, payloads, strict=True):
        output.extend(b"\0" * (-len(output) % 4))
        v.update(byteOffset=len(output), byteLength=len(blob))
        output.extend(blob)
    doc["buffers"][0]["byteLength"] = len(output)
    output.extend(b"\0" * (-len(output) % 4))
    header = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    destination.write_bytes(struct.pack("<4sIII4s", b"glTF", 2, 28 + len(header) + len(output), len(header), b"JSON")
                            + header + struct.pack("<I4s", len(output), b"BIN\0") + output)
    print(f"{material_name}: {rigid.sum():,} rigid and {(~rigid).sum():,} skinned triangles")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--material", required=True)
    args = parser.parse_args()
    extract(args.input, args.output, args.material)

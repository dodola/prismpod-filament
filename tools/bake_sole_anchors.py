"""Fit heel and forefoot supports to the bundled VRMs' weighted bind-pose vertices."""
from collections import defaultdict
import base64
import hashlib
import json
from pathlib import Path
import struct

import numpy as np

# Packaging reorders triangles and removes unused streams. The original downloads
# below have the same weighted shoe vertices as these specific packaged revisions.
ORIGINAL_FILES = {
    "12d28e436b2ea65c13f0db0fa74221ca26c86ab23bfb8ab7daca619cb34f3b36":
        (24455724, "7cc2e8986c84a38c8522fe8a3ad35dd5bb97fa6625214cb530f4552af14a73d3"),
    "b6a8fa131db3393a52d5c74951b58ff795d3abd4fb1f6073cedc8a42f847ad91":
        (5571884, "0fb8820c3a593dfbefe2c7d2d7d7abf97daff99decabe4b83e594ded904d517f"),
}


def accessor(doc, binary, index):
    item = doc["accessors"][index]
    view = doc["bufferViews"][item["bufferView"]]
    if view["buffer"] != 0 or "sparse" in item:
        raise ValueError("Expected a dense accessor in the embedded buffer")
    width = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}[item["type"]]
    dtype = np.dtype({5121: "u1", 5123: "<u2", 5125: "<u4", 5126: "<f4"}[item["componentType"]])
    data = np.ndarray((item["count"], width), dtype, binary,
                      view.get("byteOffset", 0) + item.get("byteOffset", 0),
                      (view.get("byteStride", width * dtype.itemsize), dtype.itemsize))
    return data / np.iinfo(dtype).max if item.get("normalized") else data


def world_matrices(doc):
    result = {}
    def visit(index, parent):
        node = doc["nodes"][index]
        if "matrix" in node:
            local = np.array(node["matrix"]).reshape(4, 4).T
        else:
            quat = np.array(node.get("rotation", [0, 0, 0, 1]), dtype=float)
            x, y, z, w = quat / np.linalg.norm(quat)
            rotate = np.array([[1-2*(y*y+z*z), 2*(x*y-z*w), 2*(x*z+y*w)],
                               [2*(x*y+z*w), 1-2*(x*x+z*z), 2*(y*z-x*w)],
                               [2*(x*z-y*w), 2*(y*z+x*w), 1-2*(x*x+y*y)]])
            local = np.eye(4)
            local[:3,:3] = rotate @ np.diag(node.get("scale", [1, 1, 1]))
            local[:3,3] = node.get("translation", [0, 0, 0])
        result[index] = parent @ local
        for child in node.get("children", []):
            visit(child, result[index])
    for index in doc["scenes"][doc.get("scene", 0)]["nodes"]:
        visit(index, np.eye(4))
    return result


def sole(doc, binary, worlds, foot, toe, forward):
    def descendants(node):
        yield node
        for child in doc["nodes"][node].get("children", []):
            yield from descendants(child)
    family = list(descendants(foot))
    points, flex, surface = [], [], []
    origin = worlds[foot][:3,3]
    for node in doc["nodes"]:
        if "skin" not in node or "mesh" not in node:
            continue
        skin = doc["skins"][node["skin"]]
        if foot not in skin["joints"]:
            continue
        table = np.asarray(skin["joints"])
        binds = accessor(doc, binary, skin["inverseBindMatrices"]).reshape(-1, 4, 4).transpose(0, 2, 1)
        frame = worlds[foot] @ binds[skin["joints"].index(foot)]
        draws = defaultdict(list)
        for prim in doc["meshes"][node["mesh"]]["primitives"]:
            a = prim["attributes"]
            if "JOINTS_0" in a and "WEIGHTS_0" in a:
                key = (a["POSITION"], a["JOINTS_0"], a["WEIGHTS_0"])
                draws[key].append(prim.get("indices"))
        for (pos, joints, weights), indices in draws.items():
            vertices = accessor(doc, binary, pos)
            used = (np.arange(len(vertices)) if None in indices else
                    np.unique(np.concatenate([accessor(doc, binary, i).ravel() for i in indices])))
            joint_slots = accessor(doc, binary, joints)[used]
            joint_ids = table[joint_slots]
            amounts = accessor(doc, binary, weights)[used]
            active = (np.isin(joint_ids, family) * amounts).sum(axis=1) > .55
            positions = vertices[used[active]]
            bind_points = positions @ frame[:3,:3].T + frame[:3,3]
            points.append(bind_points)
            flex.append(((joint_ids[active] == toe) * amounts[active]).sum(axis=1))
            shoe = bind_points[:,1] < origin[1] + .035
            if np.any(shoe):
                p = np.column_stack((positions[shoe], np.ones(shoe.sum())))
                w = amounts[active][shoe].astype(float)
                w /= w.sum(axis=1, keepdims=True)
                local = np.einsum("nvij,nj->nvi", binds[joint_slots[active][shoe]], p)
                surface.append((joint_ids[active][shoe], local * w[:,:,None]))
    cloud = np.concatenate(points)
    # These two authored humanoids use metres. Keep the flat lower outsole and its rounded edge.
    low = cloud[:,1] < cloud[:,1].min() + .014
    strip, weight = cloud[low], np.concatenate(flex)[low]
    front = (worlds[toe][:3,3] - origin).copy() if toe is not None else np.array([0., 0., forward])
    front[1] = 0
    front /= np.linalg.norm(front)
    across = np.array([front[2], 0, -front[0]])
    along = (strip - origin) @ front
    side = (strip - origin) @ across
    length = np.ptp(along)
    ends = (along.min() + .025*length, along.max() - .025*length)
    toe_region = along > along.max() - .20*length
    use_toe = toe is not None and np.median(weight[toe_region]) > .5
    def local_point(index, region, distance):
        center = origin + front*distance + across*(side[region].min()+side[region].max())*.5
        center[1] = strip[region,1].min()
        return (np.linalg.inv(worlds[index]) @ [*center, 1])[:3].round(7).tolist()
    # Homogeneous weighted bind coordinates let the renderer project the *deformed*
    # shoe onto the floor without skinning the avatar again or assuming a rigid toe.
    nodes = sorted({int(j) for ids, local in surface for j in ids[local[:,:,3] > 0]})
    rows = [np.concatenate([(local * (ids == j)[:,:,None]).sum(axis=1) for j in nodes], axis=1)
            for ids, local in surface]
    vertices = np.unique(np.concatenate(rows).round(7), axis=0).astype("<f4")
    return {"surface": {"nodes": nodes, "vertices": base64.b64encode(vertices.tobytes()).decode("ascii")},
            "heel": local_point(foot, along < along.min()+.20*length, ends[0]),
            "tip": local_point(toe if use_toe else foot, toe_region, ends[1]), "usesToes": bool(use_toe),
            "across": (np.linalg.inv(worlds[foot]) @ [*(across*np.ptp(side)), 0])[:3].round(7).tolist()}


def supports(path):
    raw = path.read_bytes()
    size = struct.unpack_from("<I", raw, 12)[0]
    doc = json.loads(raw[20:20+size])
    binary = raw[28+size:]
    vrm = doc["extensions"]
    legacy = "VRM" in vrm
    bones = ({entry["bone"]: entry["node"] for entry in vrm["VRM"]["humanoid"]["humanBones"]} if legacy
             else {key: entry["node"] for key, entry in vrm["VRMC_vrm"]["humanoid"]["humanBones"].items()})
    matrices = world_matrices(doc)
    profile = {side: sole(doc, binary, matrices, bones[side+"Foot"], bones.get(side+"Toes"), -1 if legacy else 1)
               for side in ("left", "right")}
    digest = hashlib.sha256(raw).hexdigest()
    sources = [(len(raw), digest)]
    if digest in ORIGINAL_FILES:
        sources.append(ORIGINAL_FILES[digest])
    profile["fileDigests"] = {str(size): base64.b64encode(bytes.fromhex(sha)).decode("ascii") for size, sha in sources}
    return profile


if __name__ == "__main__":
    models = Path(__file__).resolve().parents[1] / "app/src/main/assets/models"
    result = {"models/"+p.name: supports(p) for p in sorted(models.glob("*.vrm"))}
    (models/"sole-anchors.json").write_text(json.dumps(result, indent=2, allow_nan=False)+"\n", encoding="utf-8")

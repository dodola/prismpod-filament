"""Build small skinned shadow meshes from the two bundled VRMs, retaining their joint weights."""
from io import BytesIO
import json
from pathlib import Path
import struct

import numpy as np
from PIL import Image
from bake_sole_anchors import accessor, world_matrices

HERE=Path(__file__).resolve().parent
MODELS=HERE.parent/"app/src/main/assets/models"


def build(path):
    raw=path.read_bytes()
    n=struct.unpack_from("<I",raw,12)[0]
    doc=json.loads(raw[20:20+n])
    data=raw[28+n:]
    worlds=world_matrices(doc)
    parents={j:i for i,node in enumerate(doc["nodes"]) for j in node.get("children",[])}
    textures={}
    points,joints,local,faces=[],[],[],[]
    offset=0
    for node_id,node in enumerate(doc["nodes"]):
        if "mesh" not in node: continue
        skin=doc["skins"][node["skin"]] if "skin" in node else None
        if skin:
            joint_ids=np.array(skin["joints"])
            inverse=accessor(doc,data,skin["inverseBindMatrices"]).reshape(-1,4,4).transpose(0,2,1)
        for primitive in doc["meshes"][node["mesh"]]["primitives"]:
            a=primitive["attributes"]
            material=doc["materials"][primitive["material"]]
            if material.get("alphaMode")=="BLEND": continue
            indices=accessor(doc,data,primitive["indices"]).ravel().reshape(-1,3)
            if material.get("alphaMode")=="MASK":
                texture=material["pbrMetallicRoughness"].get("baseColorTexture")
                if texture:
                    image=doc["textures"][texture["index"]]["source"]
                    if image not in textures:
                        view=doc["bufferViews"][doc["images"][image]["bufferView"]]
                        start=view.get("byteOffset",0)
                        textures[image]=np.array(Image.open(BytesIO(data[start:start+view["byteLength"]])).convert("RGBA"))[:,:,3]
                    alpha=textures[image]
                    uv=accessor(doc,data,a["TEXCOORD_0"])[indices]
                    probe=np.concatenate([uv,uv.mean(1,keepdims=True)],axis=1)%1
                    height,width=alpha.shape
                    coverage=alpha[(probe[:,:,1]*height).astype(int)%height,(probe[:,:,0]*width).astype(int)%width]
                    indices=indices[np.max(coverage,axis=1)>=255*material.get("alphaCutoff",.5)]
            used,remap=np.unique(indices,return_inverse=True)
            if len(used)==0: continue
            p=accessor(doc,data,a["POSITION"])[used]
            xyz1=np.column_stack((p,np.ones(len(p))))
            if skin:
                ids=accessor(doc,data,a["JOINTS_0"])[used].astype(int)
                weights=accessor(doc,data,a["WEIGHTS_0"])[used].astype(float)
                weights=np.where(weights>.008,weights,0)
                weights/=np.maximum(weights.sum(1,keepdims=True),1.e-8)
                bones=joint_ids[ids]
                bound=np.einsum("nkij,nj->nki",inverse[ids],xyz1)*weights[:,:,None]
            else:
                owner=parents.get(node_id,node_id)
                bones=np.full((len(p),4),owner)
                bound=np.zeros((len(p),4,4))
                bound[:,0,:]=xyz1@(np.linalg.inv(worlds[owner])@worlds[node_id]).T
            neutral=np.einsum("nkij,nkj->ni",np.array([worlds[i] for i in range(len(doc["nodes"]))])[bones],bound)[:,:3]
            points.append(neutral);joints.append(bones);local.append(bound)
            faces.append(remap.reshape(-1,3)+offset)
            offset+=len(p)
    xyz,ids,bound,indices=map(np.concatenate,(points,joints,local,faces))
    # Cluster the bind mesh, then keep a real, weighted source vertex per cell.
    # Reusing the source triangles preserves gaps between the limbs and twin tails.
    step=np.ptp(xyz[:,1])/24
    cells=np.floor((xyz-xyz.min(0))/step+.19).astype(int)
    _,mapping=np.unique(cells,axis=0,return_inverse=True)
    centroids=np.column_stack([np.bincount(mapping,weights=c)/np.bincount(mapping) for c in xyz.T])
    distance=np.sum((xyz-centroids[mapping])**2,axis=1)
    order=np.lexsort((distance,mapping))
    keep=order[np.r_[True,np.diff(mapping[order])!=0]]
    faces=np.unique(np.sort(mapping[indices],axis=1),axis=0)
    faces=faces[np.all(np.diff(faces,axis=1)!=0,axis=1)]
    keep_used,indices=np.unique(faces,return_inverse=True)
    keep=keep[keep_used]
    ids,bound=ids[keep],bound[keep]
    ids[bound[:,:,3]==0]=ids[bound[:,:,3]>0][0]
    nodes,bone_indices=np.unique(ids,return_inverse=True)
    assert len(nodes)<256 and len(keep)<65536
    # Four-byte alignment permits direct access by the ARM renderer.
    palette=nodes.astype("<i4").tobytes()
    payload=b"".join((struct.pack("<4sIII",b"FSC1",len(nodes),len(keep),len(faces)),palette,
        bone_indices.reshape(-1,4).astype("u1").tobytes(),bound.astype("<f4").tobytes(),
        indices.reshape(-1,3).astype("<u2").tobytes()))
    destination=path.with_suffix(".caster")
    destination.write_bytes(payload)
    print(destination.name,len(nodes),"bones",len(keep),"vertices",len(faces),"triangles",len(payload),"bytes")


if __name__=="__main__":
    for file in ("raki.vrm","model-2.vrm"):
        build(MODELS/file)

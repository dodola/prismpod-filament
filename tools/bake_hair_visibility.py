"""Bake Raki's two-sided ambient and studio-panel visibility using Blender's ray tracer.

blender -b -P tools/bake_hair_visibility.py -- OUTPUT.bin BUNDLED.vrm ORIGINAL.vrm
The two input layouts share the character, but have different vertex and skin streams.
Each vertex stores front and back hemispherical access plus visibility to the key
and rim panels. bake_hair_indices.py adds the optional bundled studio draw lists.
"""
import json
import math
from pathlib import Path
import struct
import sys
import tempfile

import bpy
import numpy as np
from mathutils import Vector
from mathutils.bvhtree import BVHTree

sys.path.insert(0,str(Path(__file__).resolve().parent))
from bake_sole_anchors import world_matrices


def array(doc, data, index):
    a=doc["accessors"][index]
    view=doc["bufferViews"][a["bufferView"]]
    width={"SCALAR":1,"VEC2":2,"VEC3":3,"VEC4":4,"MAT4":16}[a["type"]]
    dt=np.dtype({5121:"u1",5123:"<u2",5125:"<u4",5126:"<f4"}[a["componentType"]])
    values=np.ndarray((a["count"],width),dtype=dt,buffer=data,
                      offset=view.get("byteOffset",0)+a.get("byteOffset",0),
                      strides=(view.get("byteStride",width*dt.itemsize),dt.itemsize))
    return values/np.iinfo(dt).max if a.get("normalized") else values


def unit(value):
    return value/np.maximum(np.linalg.norm(value,axis=-1,keepdims=True),1e-11)


def studio_samples(points):
    # VRM 0's forward axis is -Z. The renderer turns and normalizes the neutral figure into its booth.
    facing=np.array([-1.,1.,-1.])
    oriented=points*facing
    lo,hi=oriented.min(0),oriented.max(0)
    origin=(lo+hi)*.5
    origin[1]=lo[1]
    scale=2.4/(hi[1]-lo[1])
    panels=[((-.95,2.52,1.05),(0,-1,0),(.94,.95)),((.96,2.08,-.75),(-.96,-.58,.83),(.34,.56))]
    result=[]
    for center,axis,size in panels:
        normal=unit(np.array(axis,dtype=float))
        across=unit(np.cross(normal,[0,1,0])) if abs(normal[1])<.99 else np.array([1.,0.,0.])
        up=np.cross(across,normal)
        coords=[]
        for y in range(5):
            for x in range(5):
                point=center+across*((x+.5)/5-.5)*size[0]+up*((y+.5)/5-.5)*size[1]
                coords.append(Vector((point/scale+origin)*facing))
        result.append(coords)
    return result


def alpha_images(doc,data):
    images={}
    with tempfile.TemporaryDirectory() as tmp:
        for i,m in enumerate(doc["materials"]):
            if m.get("alphaMode")!="MASK": continue
            tex=doc["textures"][m["pbrMetallicRoughness"]["baseColorTexture"]["index"]]["source"]
            if tex not in images:
                v=doc["bufferViews"][doc["images"][tex]["bufferView"]]
                where=v.get("byteOffset",0)
                file=Path(tmp)/(str(tex)+".png")
                file.write_bytes(data[where:where+v["byteLength"]])
                image=bpy.data.images.load(str(file))
                pixels=np.empty(len(image.pixels),np.float32)
                image.pixels.foreach_get(pixels)
                width,height=image.size
                images[tex]=np.flipud(pixels.reshape(height,width,4)[:,:,3]).copy()
                bpy.data.images.remove(image)
    return images


def bake(path):
    raw=path.read_bytes()
    n=struct.unpack_from("<I",raw,12)[0]
    doc=json.loads(raw[20:20+n])
    data=raw[28+n:]
    assert doc["extensions"]["VRM"]["meta"]["title"]=="Raki Kazuki"
    worlds=world_matrices(doc)
    human={b["bone"]:b["node"] for b in doc["extensions"]["VRM"]["humanoid"]["humanBones"]}
    reach=.68*np.linalg.norm(worlds[human["head"]][:3,3]-worlds[human["hips"]][:3,3])
    images=alpha_images(doc,data)
    vertices,polys,coat=[],[],{}
    offset=0
    for ni,node in enumerate(doc["nodes"]):
        if "mesh" not in node: continue
        mesh=doc["meshes"][node["mesh"]]
        skin=doc["skins"][node["skin"]] if "skin" in node else None
        if skin:
            inverse=array(doc,data,skin["inverseBindMatrices"]).reshape(-1,4,4).transpose(0,2,1)
            palette=np.array([worlds[j] for j in skin["joints"]])@inverse
        for prim in mesh["primitives"]:
            mat=doc["materials"][prim["material"]]
            if mat.get("alphaMode")=="BLEND": continue
            at=prim["attributes"]; key=at["POSITION"]
            positions=array(doc,data,key)
            if skin:
                joints=array(doc,data,at["JOINTS_0"]);weights=array(doc,data,at["WEIGHTS_0"])
                transform=(palette[joints]*weights[:,:,None,None]).sum(1)
            else: transform=np.broadcast_to(worlds[ni],(len(positions),4,4))
            p=(transform[:,:3,:3]@positions[:,:,None])[:,:,0]+transform[:,:3,3]
            normal=unit((transform[:,:3,:3]@array(doc,data,at["NORMAL"])[:,:,None])[:,:,0])
            uv=array(doc,data,at["TEXCOORD_0"])
            tri=array(doc,data,prim["indices"]).reshape(-1,3)
            if mat["name"].lower() in ("raki_hair_front","raki_hair_back"):
                coat[key]=(p,normal)
            if mat.get("alphaMode")=="MASK":
                tex=doc["textures"][mat["pbrMetallicRoughness"]["baseColorTexture"]["index"]]["source"]
                alpha=images[tex];h,w=alpha.shape
                samples=uv[tri]
                samples=np.concatenate([samples,samples.mean(1,keepdims=True)],axis=1)
                x,y=np.floor(samples*np.array([w,h])).astype(int).transpose(2,0,1)
                # Skip transparent cards in the approximate blocker mesh.
                tri=tri[np.any(alpha[y%h,x%w]>=mat.get("alphaCutoff",.5),axis=1)]
            vertices.append(p);polys.append(tri.astype(np.int32)+offset);offset+=len(p)
    points=np.concatenate(vertices)
    mesh=BVHTree.FromPolygons(points.tolist(),np.concatenate(polys).tolist(),all_triangles=True)
    panels=studio_samples(points)
    # Fixed angular samples in bind space give identical visibility on duplicated UV seams.
    dirs=[]
    for i in range(96):
        y=1-2*(i+.5)/96
        r=math.sqrt(1-y*y);angle=i*math.pi*(3-math.sqrt(5))
        dirs.append([r*math.cos(angle),y,r*math.sin(angle)])
    dirs=np.array(dirs)
    rays=[Vector(row) for row in dirs]
    epsilon=float(reach*.001)
    cache={}
    streams=[]
    for key,(p,n) in coat.items():
        values=np.empty((len(p),4),np.uint8)
        for idx,(position,normal) in enumerate(zip(p,n)):
            ck=tuple(np.round(np.r_[position,normal]*1e5).astype(int))
            if ck not in cache:
                cosine=dirs@normal
                origin=Vector(position);padding=Vector(normal)*epsilon
                front=origin+padding
                rear=origin-padding
                vis=np.ones(len(rays))
                for k,ray in enumerate(rays):
                    start=(front if cosine[k]>=0 else rear)+ray*epsilon
                    _,_,face,dist=mesh.ray_cast(start,ray,reach)
                    if face is not None:
                        vis[k]=1-(1-dist/reach)**2
                forward=np.maximum(cosine,0); back=np.maximum(-cosine,0)
                ao=vis@forward/forward.sum()
                back_ao=vis@back/back.sum()
                directional=[]
                for panel in panels:
                    clear=0
                    for sample in panel:
                        delta=sample-origin
                        ray=delta.normalized()
                        start=(front if ray.dot(padding)>=0 else rear)+ray*epsilon
                        _,_,blocker,_=mesh.ray_cast(start,ray,delta.length)
                        clear+=blocker is None
                    directional.append(clear/len(panel))
                cache[ck]=np.rint(255*np.array([ao,back_ao,*directional])).astype(np.uint8)
            values[idx]=cache[ck]
        streams.append((key,values))
        print(path.name,key,len(p),"front visibility",values[:,0].mean()/255,flush=True)
    return struct.pack("<II",len(raw),len(streams))+b"".join(
        struct.pack("<II",key,len(values))+values.tobytes() for key,values in streams)


if __name__=="__main__":
    dest,*models=map(Path,sys.argv[sys.argv.index("--")+1:])
    samples=[bake(p) for p in models]
    dest.write_bytes(b"HFV1"+struct.pack("<I",len(samples))+b"".join(samples))

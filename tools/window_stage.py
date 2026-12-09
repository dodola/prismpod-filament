"""Geometry and area lights of the portrait exhibit, authored in native world units."""
from math import cos, sin, pi
import bpy
import numpy as np


W, H = 800, 1280
SCREEN_H = 2.68
SCREEN_W = SCREEN_H * W / H
MOUTH = 1.18
BACK = -.94
CENTRE_Y = 1.326
EYE_Y = 1.48
EYE_DISTANCE = 4.65
TRACKING_GAIN = .58


def surface(name, rgb, roughness, specular=.2, emission=0):
    material = bpy.data.materials.new(name)
    material.use_nodes = True
    shader = next(n for n in material.node_tree.nodes if n.type=="BSDF_PRINCIPLED")
    shader.inputs["Base Color"].default_value = (*rgb, 1)
    shader.inputs["Roughness"].default_value = roughness
    shader.inputs["Specular IOR Level"].default_value = specular
    if emission:
        shader.inputs["Emission Color"].default_value = (*rgb, 1)
        shader.inputs["Emission Strength"].default_value = emission
    return material


def rim_loop(half_width, low, high, radius, depth):
    # Counterclockwise from the upper right. Adjacent loops share the same corners.
    corners = ((half_width-radius, high-radius), (-half_width+radius, high-radius),
               (-half_width+radius, low+radius), (half_width-radius, low+radius))
    points = []
    for corner, (cx, cy) in enumerate(corners):
        for subdivision in range(9):
            angle = .5*pi*(corner+subdivision/8)
            points.append((cx+radius*cos(angle), cy+radius*sin(angle), depth))
    return points


def make_shell(point):
    # The screen itself passes through the face of the lip. Its last return and
    # the side walls meet at the same vertices, including the rounded corners.
    profiles = [
        (.97, -.19, 2.84, .06, MOUTH, "face"),
        (.812, .025, 2.631, .038, MOUTH, "face"),
        (.807, .030, 2.626, .038, MOUTH, "face"),
        (.803, .034, 2.622, .038, MOUTH-.0015, "lip"),
        (.801, .036, 2.620, .039, MOUTH-.005, "lip"),
        (.801, .036, 2.620, .039, MOUTH-.012, "lip"),
        (.804, .033, 2.623, .041, MOUTH-.021, "lip"),
        (.832, .008, 2.654, .045, MOUTH-.074, "return"),
        (.840, .001, 2.664, .045, MOUTH-.096, "return"),
        (.842, 0, 2.665, .044, MOUTH-.116, "wall"),
        (.8416, 0, 2.665, .044, MOUTH-.145, "wall"),
        (.8165, 0, 2.665, .048, BACK+.112, "wall"),
        (.816, 0, 2.665, .048, BACK+.075, "wall")]
    flat_end=len(profiles)-1
    radius = .075
    for i in range(1, 10):
        theta = .5*pi*i/9
        inward = radius*(1-cos(theta))
        profiles.append((.816-inward, inward, 2.665-inward, .048, BACK+radius*(1-sin(theta)), "cove"))
    materials = [
        surface("Satin porcelain / mouth", (.81,.786,.732), .53, .3),
        surface("Rolled inside edge", (.785,.777,.75), .56, .27),
        surface("Soft inner return", (.735,.738,.73), .70),
        surface("Warm-white floor", (.783,.756,.711), .81, .19),
        surface("Cool-white back", (.713,.742,.776), .90, .16),
        surface("Left inner wall", (.775,.759,.731), .86),
        surface("Right inner wall", (.749,.760,.774), .86),
        surface("Diffuse ceiling", (.785,.795,.81), .85, .13)]
    pigments=[]
    for i,mat in enumerate(materials):
        shader=next(n for n in mat.node_tree.nodes if n.type=="BSDF_PRINCIPLED")
        pigments.append(np.array(shader.inputs["Base Color"].default_value[:3]))
        if i>=3:
            tint=mat.node_tree.nodes.new("ShaderNodeVertexColor")
            tint.layer_name="Ceramic"
            mat.node_tree.links.new(tint.outputs["Color"],shader.inputs["Base Color"])
    mesh = bpy.data.meshes.new("Continuous moulded display insert")
    vertices, polygons, groups = [], [], []
    rings=[]
    for i, (x, lo, hi, r, depth, band) in enumerate(profiles):
        ring = rim_loop(x, lo, hi, r, depth)
        rings.append(np.array(ring))
        count = len(ring)
        vertices.extend(point(p) for p in ring)
        if not i:
            continue
        for j in range(count):
            end = (j+1) % count
            prev, curr = (i-1)*count, i*count
            polygons.append((prev+j,prev+end,curr+end,curr+j))
            if band in ("face","lip","return"):
                groups.append({"face":0, "lip":1, "return":2}[band])
            else:
                a, b = ring[j], ring[end]
                # For the inner wall the surface normal points into the cavity.
                dx, dy = b[0]-a[0], b[1]-a[1]
                material = ((3 if dx>0 else 7) if abs(dx)>abs(dy) else (6 if dy>0 else 5))
                groups.append(4 if band=="cove" and i==len(profiles)-1 else material)
    last = (len(profiles)-1)*count
    polygons.append(tuple(last+j for j in range(count)))
    groups.append(4)
    mesh.from_pydata(vertices, [], polygons)
    for mat in materials:
        mesh.materials.append(mat)
    tints=mesh.color_attributes.new("Ceramic","FLOAT_COLOR","CORNER")
    for face, index in zip(mesh.polygons, groups):
        face.material_index = index
        face.use_smooth=True
        if index>=3:
            for loop in face.loop_indices:
                row = mesh.loops[loop].vertex_index//count
                blend=min(1,max(0,(row-flat_end)/9))
                blend=blend*blend*(3-2*blend)
                tints.data[loop].color=(*((1-blend)*pigments[index]+blend*pigments[4]),1)
    mesh.update()
    # At the ends of each quarter-circle, its exact tangent is parallel to the
    # adjoining flat panel. Avoid interpolating a rounded corner across a long flat face.
    normals=[]
    for i,ring in enumerate(rings):
        before=ring-rings[max(0,i-1)]
        after=rings[min(len(rings)-1,i+1)]-ring
        along=before/np.maximum(np.linalg.norm(before,axis=1,keepdims=True),1e-10)
        along+=after/np.maximum(np.linalg.norm(after,axis=1,keepdims=True),1e-10)
        for j in range(count):
            angle=(j//9+(j%9)/8)*pi/2
            n=np.cross((-sin(angle),cos(angle),0),along[j])
            if i==0 or i==len(rings)-1:n=np.array([0,0,1.])
            normals.append(point(n/np.linalg.norm(n)))
    mesh.normals_split_custom_set_from_vertices(normals)
    obj = bpy.data.objects.new("Recessed white booth", mesh)
    bpy.context.scene.collection.objects.link(obj)
    return obj


def set_panel(scene, point, name, origin, aim, size, power, tint):
    obj = scene.objects.get(name)
    if obj is None:
        obj = bpy.data.objects.new(name,bpy.data.lights.new(name,"AREA"))
        scene.collection.objects.link(obj)
    obj.data.shape = "RECTANGLE"
    obj.data.size, obj.data.size_y = size
    obj.data.energy = power
    obj.data.color = tint
    obj.location = point(origin)
    obj.rotation_euler = (point(aim)-obj.location).to_track_quat("-Z","Y").to_euler()


def light_window(scene, point):
    set_panel(scene,point,"Upper left diffuser",(-.40,2.59,.68),(-.40,1.25,.68),(.71,.82),98,(1,.903,.805))
    set_panel(scene,point,"Front bounce card",(-.06,1.87,3.12),(0,1.35,.02),(1.70,1.65),62,(.93,.962,1))
    set_panel(scene,point,"Back strip",(.753,2.08,-.54),(0,1.60,.10),(.16,.60),15,(.80,.905,1))
    set_panel(scene,point,"Rear wall wash",(0,2.55,-.46),(0,1.67,-.94),(1.21,.12),4.8,(.65,.82,1))
    # External white bounce panels illuminate the rolled mouth. The walls shield
    # the figure from these shallow rays, preserving contrast in the face and hands.
    set_panel(scene,point,"Left exterior softbox",(-1.70,1.49,1.73),(-.80,1.36,1.18),
              (.58,2.08),30,(1,.965,.91))
    set_panel(scene,point,"Right exterior softbox",(1.70,1.46,1.73),(.80,1.36,1.18),
              (.58,2.08),26,(.92,.965,1))
    ambient=next(n for n in scene.world.node_tree.nodes if n.type=="BACKGROUND")
    ambient.inputs[0].default_value=(.935,.95,.97,1)
    ambient.inputs[1].default_value=.49


def satin_shell(point):
    shell = make_shell(point)
    color = shell.data.color_attributes["Ceramic"].data
    values = np.empty((len(color), 4), dtype=np.float32)
    color.foreach_get("color", values.ravel())
    neutral = values[:, :3] @ np.array([.2126, .7152, .0722], dtype=np.float32)
    values[:, :3] = neutral[:, None] + .62 * (values[:, :3] - neutral[:, None])
    color.foreach_set("color", values.ravel())
    for slot, rgb, roughness, specular in (
        (0, (.833, .819, .788), .46, .32),
        (1, (.792, .790, .776), .37, .37),
        (2, (.755, .754, .746), .66, .24),
    ):
        mat = shell.material_slots[slot].material
        bsdf = next(n for n in mat.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
        bsdf.inputs["Base Color"].default_value = (*rgb, 1)
        bsdf.inputs["Roughness"].default_value = roughness
        bsdf.inputs["Specular IOR Level"].default_value = specular
    return shell


def light_porcelain(scene, point, scheme="side"):
    light_window(scene, point)
    if scheme == "side":
        origin, aim, size, power = (-.45, 2.57, .73), (-.45, 1.10, .67), (.64, .78), 102
        bounce, rear = 54, 11
    else:
        origin, aim, size, power = (-.34, 2.57, .72), (-.34, 1.10, .65), (.82, .81), 98
        bounce, rear = 59, 13
    set_panel(scene, point, "Upper left diffuser", origin, aim, size, power, (1., .927, .852))
    set_panel(scene, point, "Front bounce card", (.10, 1.69, 3.07), (0, 1.37, .02),
              (1.76, 1.57), bounce, (.956, .982, 1.))
    set_panel(scene, point, "Back strip", (.67, 2.02, -.54), (.02, 1.49, .09),
              (.15, .56), rear, (.80, .909, 1.))
    set_panel(scene, point, "Rear wall wash", (.03, 2.55, -.34), (.03, 1.65, -.94),
              (1.19, .17), 5.6, (.77, .87, 1.))
    ambient = next(n for n in scene.world.node_tree.nodes if n.type == "BACKGROUND")
    ambient.inputs[1].default_value = .52

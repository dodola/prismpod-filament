"""Bake the design's ceramic insert for Filament. Run with Blender 4.5 in background mode."""
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import bpy
from mathutils import Vector
from mathutils.bvhtree import BVHTree
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from build_booth import pack_room
from window_stage import BACK, CENTRE_Y, EYE_DISTANCE, EYE_Y, MOUTH, SCREEN_H, TRACKING_GAIN, satin_shell, light_porcelain


def native(v):
    return np.column_stack((v[:, 0], v[:, 2], -v[:, 1]))


def point(v):
    return Vector((v[0], -v[2], v[1]))


def subdivide(source):
    mesh = source.data
    ring = len(mesh.polygons[-1].vertices)
    positions = np.array([v.co[:] for v in mesh.vertices])
    rings = positions.reshape(-1, ring, 3)
    step = .10
    around = np.maximum(1, np.ceil(np.linalg.norm(np.roll(rings, -1, axis=1)-rings, axis=2).max(0) / step)).astype(int)
    depth = np.maximum(1, np.ceil(np.linalg.norm(np.diff(rings, axis=0), axis=2).max(1) / step)).astype(int)
    vertices, normals, pigments, groups, triangles, slots = [], [], [], [], [], []
    source_tint = mesh.color_attributes["Ceramic"]

    def patch(corners, shades, dyes, nx, ny, material):
        base = len(vertices)
        for iy in range(ny+1):
            v = iy/ny
            for ix in range(nx+1):
                u = ix/nx
                w = np.array([(1-u)*(1-v), u*(1-v), u*v, (1-u)*v])
                vertices.append(w @ corners)
                n = w @ shades
                normals.append(n/max(1.e-9, np.linalg.norm(n)))
                pigments.append(w @ dyes)
                groups.append(material)
        for iy in range(ny):
            for ix in range(nx):
                a = base + iy*(nx+1) + ix
                if ny != 1 or not np.allclose(corners[2], corners[3]):
                    triangles.append((a, a+nx+2, a+nx+1))
                    slots.append(material)
                triangles.append((a, a+1, a+nx+2))
                slots.append(material)

    for i, face in enumerate(mesh.polygons):
        indices = list(face.vertices)
        mat = face.material_index
        p = positions[indices]
        n = np.array([mesh.corner_normals[j].vector[:] for j in face.loop_indices])
        if mat >= 3:
            c = np.array([source_tint.data[j].color[:3] for j in face.loop_indices])
        else:
            shader = next(n for n in mesh.materials[mat].node_tree.nodes if n.type == "BSDF_PRINCIPLED")
            color = shader.inputs["Base Color"].default_value[:3]
            c = np.tile(color, (len(indices), 1))
        if len(indices) == 4:
            patch(p, n, c, around[i % ring], depth[i // ring], mat)
        else:
            center = np.mean(p, axis=0)
            layers = 14
            for j in range(ring):
                end = (j+1) % ring
                pair = p[[j,end]]
                for layer in range(layers):
                    outer = center + (pair-center)*(1-layer/layers)
                    inner = center + (pair-center)*(1-(layer+1)/layers)
                    patch(np.vstack([outer,inner[::-1]]), np.tile(point((0,0,1)), (4,1)),
                          np.tile(c[0], (4,1)), around[j], 1, mat)
    baked = bpy.data.meshes.new("Ceramic receiver samples")
    baked.from_pydata(vertices, [], triangles)
    for material in mesh.materials:
        baked.materials.append(material)
    baked.polygons.foreach_set("material_index", np.asarray(slots, dtype=np.int32))
    baked.polygons.foreach_set("use_smooth", np.ones(len(triangles), dtype=bool))
    baked.update()
    baked.normals_split_custom_set_from_vertices(normals)
    attr = baked.color_attributes.new("Ceramic", "FLOAT_COLOR", "POINT")
    pigments = np.asarray(pigments)
    rgba = np.column_stack((pigments, np.ones(len(pigments)))).astype(np.float32)
    attr.data.foreach_set("color", rgba.ravel())
    target = baked.color_attributes.new("Incident light", "FLOAT_COLOR", "POINT")
    baked.color_attributes.active_color = target
    source.data = baked
    return native(np.asarray(vertices)), native(np.asarray(normals)), pigments, np.array(groups), triangles, target


def display(linear):
    rgb = np.maximum(linear, 0) * 2**-1.02
    low = rgb.min(1, keepdims=True)
    rgb -= np.where(low < .08, low-6.25*low*low, .04)
    peak = rgb.max(1, keepdims=True)
    new_peak = 1-.24**2 / np.maximum(peak-.52,.24)
    mix = 1-1/(1+.15*np.maximum(0,peak-new_peak))
    shoulder = rgb*new_peak/np.maximum(peak, 1.e-7)*(1-mix) + mix*new_peak
    return np.clip(np.where(peak < .76, rgb, shoulder), 0, 1)


def view_samples(scene, shell, original, xyz, normals, full, direct):
    # Re-sample the visible ceramic from denoised radiance passes. Point bakes
    # alone have high variance at grazing angles on the narrow rolled edge.
    shell.data = original
    bpy.context.view_layer.update()
    tree = BVHTree.FromObject(shell, bpy.context.evaluated_depsgraph_get())
    scene.cycles.samples = 128
    scene.cycles.use_denoising = scene.cycles.use_adaptive_sampling = True
    scene.cycles.adaptive_threshold = .013
    scene.render.use_persistent_data = True
    w, h = 720, 1152
    scene.render.resolution_x, scene.render.resolution_y = w, h
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = "OPEN_EXR"
    scene.render.image_settings.color_depth = "32"
    cam = scene.camera
    cam.data.sensor_fit = "VERTICAL"
    cam.data.sensor_height = 32
    height = SCREEN_H * 1.25
    cam.data.lens = 32*EYE_DISTANCE/height
    cam.data.shift_y = (CENTRE_Y-EYE_Y)/height
    ambient = next(n for n in scene.world.node_tree.nodes if n.type == "BACKGROUND")
    accum = [np.zeros_like(full), np.zeros_like(direct)]
    weights = np.zeros((len(xyz),1))
    with TemporaryDirectory() as tmp:
        path = Path(tmp)/"radiance.exr"
        scene.render.filepath = str(path)
        for angle in [0,-15,15]:
            eye_x = TRACKING_GAIN*EYE_DISTANCE*np.tan(np.radians(angle))
            eye = np.array([eye_x, EYE_Y, MOUTH+EYE_DISTANCE])
            cam.location = point(eye)
            cam.data.shift_x = -eye_x/height
            rays = xyz-eye
            distances = np.linalg.norm(rays, axis=1)
            directions = rays/distances[:,None]
            thickness = EYE_DISTANCE/(eye[2]-xyz[:,2])
            px = (eye_x + rays[:,0]*thickness)*h/height + w*.5 - .5
            py = (EYE_Y + rays[:,1]*thickness-CENTRE_Y)*h/height + h*.5 - .5
            facing = np.maximum(0, -np.sum(directions*normals,axis=1))
            visible = (px >= 0) & (py >= 0) & (px < w-1) & (py < h-1) & (facing > .025)
            origin = point(eye)
            for i in np.flatnonzero(visible):
                hit = tree.ray_cast(origin, point(directions[i]), float(distances[i]+.006))[3]
                visible[i] = hit is not None and abs(hit-distances[i]) < .007
            weight = (visible*facing**2*(2 if angle == 0 else 1))[:,None]
            weights += weight
            px, py = np.clip(px,0,w-1.001), np.clip(py,0,h-1.001)
            x, y = px.astype(int), py.astype(int)
            u, v = (px-x)[:,None], (py-y)[:,None]
            light_porcelain(scene, point)
            for step in range(2):
                if step:
                    for light in bpy.data.lights:
                        if light.name != "Upper left diffuser":
                            light.energy = 0
                    ambient.inputs["Strength"].default_value = 0
                scene.cycles.diffuse_bounces = scene.cycles.glossy_bounces = 0 if step else 4
                bpy.ops.render.render(write_still=True)
                im = bpy.data.images.load(str(path), check_existing=False)
                values = np.empty((h,w,4),np.float32)
                im.pixels.foreach_get(values.ravel())
                bpy.data.images.remove(im)
                rgb = values[:,:,:3]
                probe = (1-v)*((1-u)*rgb[y,x]+u*rgb[y,x+1]) + v*((1-u)*rgb[y+1,x]+u*rgb[y+1,x+1])
                accum[step] += weight*probe
    return [np.where(weights > 1.e-7, a/np.maximum(1.e-7,weights), b) for a,b in zip(accum,(full,direct))]


def bake():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 384
    scene.cycles.use_adaptive_sampling = False
    scene.cycles.max_bounces = 8
    scene.cycles.diffuse_bounces = scene.cycles.glossy_bounces = 4
    scene.cycles.seed = 19
    try:
        prefs = bpy.context.preferences.addons["cycles"].preferences
        prefs.compute_device_type = "OPTIX"
        prefs.get_devices()
        for device in prefs.devices:
            device.use = device.type == "OPTIX"
        if any(device.use for device in prefs.devices):
            scene.cycles.device = "GPU"
    except (RuntimeError, TypeError):
        pass
    scene.world = bpy.data.worlds.new("Studio ambient")
    scene.world.use_nodes = True
    light_porcelain(scene, point)
    shell = satin_shell(point)
    original = shell.data
    xyz, normal, pigment, groups, triangles, target = subdivide(shell)
    cam = bpy.data.objects.new("Bake viewpoint", bpy.data.cameras.new("Observer"))
    scene.collection.objects.link(cam)
    cam.location = point((0, CENTRE_Y, 5.83))
    cam.rotation_euler = point((0,0,-1)).to_track_quat("-Z","Y").to_euler()
    scene.camera = cam
    bpy.context.view_layer.objects.active = shell
    shell.select_set(True)
    scene.render.bake.target = "VERTEX_COLORS"

    def irradiance():
        bpy.ops.object.bake(type="COMBINED", pass_filter={"DIRECT","INDIRECT","DIFFUSE","GLOSSY","COLOR"})
        colors = np.empty((len(xyz),4), dtype=np.float32)
        target.data.foreach_get("color", colors.ravel())
        assert np.isfinite(colors).all() and np.median(colors[:,1]) > .01, np.percentile(colors, [0,50,100])
        return colors[:,:3].copy()

    full = irradiance()
    for light in bpy.data.lights:
        if light.name != "Upper left diffuser":
            light.energy = 0
    ambient = next(n for n in scene.world.node_tree.nodes if n.type == "BACKGROUND")
    ambient.inputs["Strength"].default_value = 0
    scene.cycles.diffuse_bounces = scene.cycles.glossy_bounces = 0
    direct = irradiance()
    full, direct = view_samples(scene, shell, original, xyz, normal, full, direct)
    lit, fill = display(full), display(np.maximum(0,full-direct))
    fraction = np.clip((lit[:,1]-fill[:,1])/np.maximum(.003,lit[:,1]),0,1)
    floor = (groups == 3) & (normal[:,1] > .65)
    floor_byte = np.where(floor, 128, 0)
    # With AO off, raise the tight rear corners, retaining the panel's measured hue.
    side = np.maximum(0, np.minimum(.816-np.abs(xyz[:,0]), np.minimum(xyz[:,1],2.665-xyz[:,1])))
    rear = np.maximum(0, xyz[:,2]-BACK)
    cavity = np.exp(-rear/.19) * np.exp(-side/.16) * .24
    vertices = np.round(np.column_stack((xyz, normal)), 6).astype("<f4")
    assert len(xyz) < 65536
    triangles = np.asarray(triangles, dtype=int)
    def colored(rgb, alpha):
        return np.column_stack((np.rint(255*np.clip(rgb,0,1)),alpha)).astype("u1")
    output = HERE.parent / "app/src/main/assets/world"
    for mobile, name in ((True,"window-prelit"),(False,"window")):
        base = lit if mobile else pigment
        open_color = base+(1-base)*cavity[:,None]
        alpha = floor_byte+np.rint(fraction*127) if mobile else np.full(len(xyz),255)
        open_alpha = floor_byte+np.rint(fraction*lit[:,1]/np.maximum(.003,open_color[:,1])*127) if mobile else alpha
        occluded, opened = colored(base,alpha), colored(open_color,open_alpha)
        packed = np.column_stack((vertices.view("u1"),occluded,opened))
        _, keep, remap = np.unique(packed, axis=0, return_index=True, return_inverse=True)
        indices = remap[triangles].astype("<u2")
        glb = pack_room(vertices[keep].tobytes(),indices.tobytes(),occluded[keep].tobytes(),opened[keep].tobytes(),mobile,
                        xyz.min(0).tolist(),xyz.max(0).tolist())
        (output/(name+".glb")).write_bytes(glb)
    print("Exported",len(xyz),"vertices,",len(triangles),"triangles; display-linear RGB median",np.median(lit,axis=0))


if __name__ == "__main__":
    bake()

"""Bake empty-room lighting for the mobile Filament renderer with Blender 4.5 Cycles.

Run blender -b --python bake_booth_probes.py, then python build_booth.py --prelit.
The archive contains receiver colours with all lights and with the direct key removed.
"""
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

import bpy
from mathutils import Matrix, Vector
import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from build_booth import FACES, face_grid

bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
scene.render.engine = "CYCLES"
try:
    devices = bpy.context.preferences.addons["cycles"].preferences
    devices.compute_device_type = "OPTIX"
    devices.get_devices()
    for device in devices.devices:
        device.use = device.type == "OPTIX"
    if any(device.use for device in devices.devices):
        scene.cycles.device = "GPU"
except (TypeError, RuntimeError):
    pass
scene.cycles.samples = 96
scene.cycles.use_denoising = True
scene.cycles.adaptive_threshold = .014
scene.cycles.max_bounces = 8
scene.cycles.seed = 19
scene.render.resolution_percentage = 100
scene.render.image_settings.color_mode = "RGB"
scene.view_settings.view_transform = "Khronos PBR Neutral"
scene.view_settings.look = "None"
scene.view_settings.exposure = -1.02


def axis(v):
    return Vector((v[0], -v[2], v[1]))


scale = np.array([.83, .80, .87])
x, top, back = 1.75*scale[0], 3.2*scale[1], -1.825*scale[2]
paint = {"floor": (.77,.758,.737), "ceiling": (.79,.792,.798), "back": (.74,.761,.792),
         "front": (.75,.755,.766), "left": (.74,.735,.73), "right": (.71,.734,.76)}
surfaces, shaders = {}, {}
for face in FACES:
    center = np.array(face.center)*scale
    a = np.array(face.across)*scale*face.width
    v = np.array(face.up)*scale*face.height
    corners = [center + u*a + t*v for u,t in ((-.5,-.5),(.5,-.5),(.5,.5),(-.5,.5))]
    if face.name in ("floor", "ceiling"):
        # The exhibit is open. Only the floor and ceiling continue toward the observer.
        y = center[1]
        corners = [(-12,y,12), (12,y,12), (12,y,back), (-12,y,back)]
        if face.name == "ceiling":
            corners.reverse()
    mesh = bpy.data.meshes.new(face.name)
    mesh.from_pydata([axis(p) for p in corners], [], [(0,1,2,3)])
    obj = bpy.data.objects.new(face.name, mesh)
    scene.collection.objects.link(obj)
    material = bpy.data.materials.new(face.name)
    material.use_nodes = True
    shader = material.node_tree.nodes.get("Principled BSDF")
    shader.inputs["Base Color"].default_value = (*paint[face.name],1)
    shader.inputs["Roughness"].default_value = .89
    shader.inputs["Specular IOR Level"].default_value = 0 if face.name == "ceiling" else .12
    mesh.materials.append(material)
    surfaces[face.name], shaders[face.name] = obj, shader

front = surfaces["front"]
front.visible_diffuse = front.visible_glossy = front.visible_shadow = False
front.visible_transmission = front.visible_volume_scatter = False
ceiling = shaders["ceiling"].inputs
ceiling["Emission Color"].default_value = (.88,.93,1,1)


def light(name, source, target, dimensions, power, color):
    lamp = bpy.data.lights.new(name, "AREA")
    lamp.energy, lamp.shape, lamp.size, lamp.size_y = power, "RECTANGLE", *dimensions
    lamp.color = color
    obj = bpy.data.objects.new(name, lamp)
    scene.collection.objects.link(obj)
    obj.location = axis(source)
    obj.rotation_euler = (axis(target)-obj.location).to_track_quat("-Z","Y").to_euler()
    return lamp


light("Overhead key", (-.95,2.52,1.05), (-.95,.8,1.05), (.94,.95),183,(1,.90,.80))
fill = light("Front bounce", (-.32,1.96,3.36), (-.10,1.32,-.02), (1.9,2.0),68,(.89,.945,1))
rim = light("Back strip", (.96,2.08,-.75), (0,1.5,.08), (.34,.56),19,(.84,.914,1))
scene.world = bpy.data.worlds.new("Ambient")
scene.world.use_nodes = True
world = scene.world.node_tree.nodes["Background"].inputs
world["Color"].default_value = (.70,.78,.90,1)
camera = bpy.data.cameras.new("Receiver camera")
camera.type, camera.sensor_fit, camera.clip_start = "ORTHO", "HORIZONTAL", .001
cam = bpy.data.objects.new(camera.name, camera)
scene.collection.objects.link(cam)
scene.camera = cam


def pixels(path):
    image = bpy.data.images.load(str(path), check_existing=False)
    result = np.empty(image.size[0]*image.size[1]*4, dtype=np.float32)
    image.pixels.foreach_get(result)
    result = result.reshape(image.size[1], image.size[0], 4)
    bpy.data.images.remove(image)
    return result


with TemporaryDirectory() as directory:
    tmp = Path(directory)
    output = {}
    for face in FACES:
        grid = np.array(face_grid(face))
        span = 6.01 if face.name in ("floor", "ceiling") else 1.
        across = axis(np.array(face.across)*scale)
        up = axis(np.array(face.up)*scale)
        normal = axis(face.normal)
        center = axis(np.array(face.center)*scale) + .040*normal
        width, height = face.width*across.length*span, face.height*up.length*span
        rotation = Matrix((across.normalized(),up.normalized(),normal)).transposed().to_4x4()
        rotation.translation = center
        cam.matrix_world = rotation
        camera.ortho_scale = width
        w, h = round(width*53), round(height*53)
        scene.render.resolution_x, scene.render.resolution_y = w,h
        front.hide_render = face.name != "front"
        passes = []
        for direct_only in (False, True):
            ceiling["Emission Strength"].default_value = 0 if direct_only else .82
            fill.energy, rim.energy = (0,0) if direct_only else (68,19)
            world["Strength"].default_value = 0 if direct_only else .24
            scene.cycles.diffuse_bounces = 0 if direct_only else 4
            scene.cycles.glossy_bounces = 0 if direct_only else 4
            path = tmp / "light.exr"
            scene.render.image_settings.file_format = "OPEN_EXR"
            scene.render.image_settings.color_depth = "32"
            scene.render.filepath = str(path)
            bpy.ops.render.render(write_still=True)
            passes.append(pixels(path))
        # Display-transform each light state *after* subtracting only the direct emitter.
        image = bpy.data.images.new("Display transform", w,h, alpha=False, float_buffer=True)
        for key, linear in (("full",passes[0]), ("fill",np.maximum(0,passes[0]-passes[1]))):
            linear[:,:,3] = 1.
            image.pixels.foreach_set(linear.ravel())
            path = tmp / "display.png"
            scene.render.image_settings.file_format = "PNG"
            scene.render.image_settings.color_depth = "8"
            image.save_render(str(path), scene=scene)
            encoded = pixels(path)[:,:,:3]
            rgb = np.where(encoded <= .04045, encoded / 12.92, ((encoded + .055)/1.055)**2.4)
            sampled = []
            for v in grid:
                for u in grid:
                    # Stay just inside the receiver at seams. Extend the back edge up to
                    # the far side for orbit views outside the open set used for baking.
                    uv = np.array([u,v])
                    for k,axis_z in enumerate((face.across[2],face.up[2])):
                        if axis_z and uv[k]*axis_z < -.5:
                            uv[k] = -.497*axis_z
                    for k in range(2):
                        if abs(abs(uv[k])-.5)<.004: uv[k] = np.sign(uv[k])*.493
                    fx,fy = (uv/span + .5)*[w,h] - .5
                    ix,iy = np.clip(np.round([fx,fy]).astype(int),[1,1],[w-2,h-2])
                    # Average linear sRGB texels over a small footprint before vertex quantisation.
                    sampled.append(rgb[iy-1:iy+2,ix-1:ix+2].mean((0,1)))
            output[face.name+"_"+key] = np.asarray(sampled,dtype=np.float32)
        bpy.data.images.remove(image)
    np.savez_compressed(HERE / "booth-studio-probes.npz", **output)

"""Bake the unoccupied window floor's light budget for the animated receiver."""
from pathlib import Path
import struct
import sys
from tempfile import TemporaryDirectory

import bpy
from mathutils import Matrix
import numpy as np

here=Path(__file__).resolve().parent
sys.path.insert(0,str(here))
from bake_window import point
from window_stage import satin_shell, light_porcelain


def main():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene=bpy.context.scene
    scene.render.engine="CYCLES"
    scene.cycles.samples=256
    scene.cycles.use_denoising=True
    scene.cycles.adaptive_threshold=.009
    scene.cycles.max_bounces=8
    scene.cycles.seed=17
    try:
        prefs=bpy.context.preferences.addons["cycles"].preferences
        prefs.compute_device_type="OPTIX"
        prefs.get_devices()
        for d in prefs.devices: d.use=d.type=="OPTIX"
        if any(d.use for d in prefs.devices): scene.cycles.device="GPU"
    except (TypeError,RuntimeError): pass
    scene.world=bpy.data.worlds.new("Room ambient")
    scene.world.use_nodes=True
    satin_shell(point)
    light_porcelain(scene,point)
    lights={o.data:o.data.energy for o in scene.objects if o.type=="LIGHT"}
    ambient=next(n for n in scene.world.node_tree.nodes if n.type=="BACKGROUND").inputs[1]
    sky=ambient.default_value
    cam=bpy.data.objects.new("Floor probe",bpy.data.cameras.new("Floor probe"))
    scene.collection.objects.link(cam)
    scene.camera=cam
    cam.matrix_world=Matrix.Translation(point((0,.024,.12)))
    cam.data.type,cam.data.sensor_fit="ORTHO","HORIZONTAL"
    cam.data.ortho_scale=1.72
    cam.data.clip_start=.001
    scene.render.resolution_x,scene.render.resolution_y=192,240
    scene.render.pixel_aspect_y=2.16/(1.72*240/192)
    scene.render.resolution_percentage=100
    scene.render.image_settings.file_format="OPEN_EXR"
    scene.render.image_settings.color_depth="32"
    receivers=[]
    with TemporaryDirectory() as tmp:
        path=Path(tmp)/"light.exr"
        for name in (None,"Upper left diffuser","Front bounce card","Back strip"):
            for lamp,energy in lights.items(): lamp.energy=energy if name is None or lamp.name==name else 0
            ambient.default_value=sky if name is None else 0
            scene.cycles.diffuse_bounces=scene.cycles.glossy_bounces=4 if name is None else 0
            scene.render.filepath=str(path)
            bpy.ops.render.render(write_still=True)
            im=bpy.data.images.load(str(path),check_existing=False)
            values=np.empty((240,192,4),dtype=np.float32)
            im.pixels.foreach_get(values.ravel())
            bpy.data.images.remove(im)
            # Texture v increases toward the viewer. Extend only the very edge
            # of the final flat receiver underneath the ceramic's rounded seam.
            rgb=values[::-1,:,:3].reshape(80,3,64,3,3).mean((1,3))
            rgb=rgb[np.clip(np.arange(80),5,74)[:,None],np.clip(np.arange(64),2,61)]
            receivers.append(rgb)
    radiance=np.stack(receivers,axis=2)
    assert np.isfinite(radiance).all() and np.min(radiance[:,:,0])>0
    packed=np.rint(np.clip(radiance*4096,0,65535)).astype("<u2")
    target=here.parent/"app/src/main/assets/world/floor-irradiance.bin"
    target.write_bytes(struct.pack("<4sII",b"FLI1",64,80)+packed.tobytes())
    print(target,packed.shape)


if __name__=="__main__":
    main()

"""Compile the mobile OpenGL material packages with the app's Filament matc version."""

import argparse
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("matc", help="Path to matc from Filament 1.75.1")
    args = parser.parse_args()
    main_source = Path(__file__).resolve().parents[1] / "app/src/main"
    materials = main_source / "materials"
    assets = main_source / "assets/materials"
    assets.mkdir(parents=True, exist_ok=True)

    def compile_shader(source, name, *flags):
        subprocess.run(
            [args.matc, "-p", "mobile", "-a", "opengl", *flags, "-o", str(assets / name), str(source)],
            check=True,
        )

    compile_shader(materials / "booth-shadow.mat", "booth-shadow.filamat")
    compile_shader(materials / "sole-contact.mat", "sole-contact.filamat")
    studio = (materials / "avatar-studio.mat").read_text(encoding="utf-8")
    with TemporaryDirectory() as temp:
        for surface in ("", "fiber", "wardrobe", "ribbon", "blouse"):
            for mapped in (False, True):
                prefix = "avatar-studio" + ("-" + surface if surface else "") + ("-normal" if mapped else "")
                flags = [f"-DSTUDIO_{surface.upper()}=1"] if surface else []
                if mapped:
                    flags.append("-DSTUDIO_NORMAL_MAP=1")
                for blending in ("opaque", "masked", "transparent"):
                    source = Path(temp) / f"{prefix}-{blending}.mat"
                    variant = studio.replace("blending : opaque", f"blending : {blending}", 1)
                    if surface == "fiber":
                        variant = variant.replace("variables : [ studioLight ]",
                                                  "variables : [ studioLight, studioBack, studioKey, studioEdge ]")
                    if not mapped:
                        variant = variant.replace("        { type : sampler2d, name : normalMap },\n", "")
                    if surface != "ribbon":
                        variant = variant.replace("        { type : float, name : ribbonReflectance },\n", "")
                    if surface != "fiber":
                        variant = variant.replace("        { type : float, name : fiberVisibility },\n", "")
                    source.write_text(variant, encoding="utf-8")
                    compile_shader(source, f"{source.stem}.filamat", *flags)


if __name__ == "__main__":
    main()

"""Populate the arm64 speech runtime and offline Mandarin voice assets from pinned upstream releases."""

import argparse
import hashlib
from pathlib import Path
import shutil
import tarfile
from urllib.request import Request, urlopen
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
FILES = {
    "runtime.aar": ("v1.12.39/sherpa-onnx-static-link-onnxruntime-1.12.39.aar",
                    "fc2264f9c1bd287ab3a645a8f4941581ba55b110db082f65ba1fe0b6028dc471"),
    "asr.tar.bz2": ("asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2",
                    "2cbd71b640d9c37d3784f29367333a4577b0398b62e9deeed418170b081cba8b"),
    "tts.tar.bz2": ("tts-models/vits-icefall-zh-aishell3.tar.bz2",
                    "ab468db3a3308cdd861495e0db2f25d79418a0c00639f74944c7cdf5dd8c6ec1"),
}
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("downloads", type=Path, help="directory for the three pinned upstream archives")
args = parser.parse_args()
args.downloads.mkdir(parents=True, exist_ok=True)
archives = {}
for filename, (release, digest) in FILES.items():
    local = args.downloads / filename
    if not local.is_file():
        download = local.with_suffix(".partial")
        request = Request(BASE + release, headers={"User-Agent": "Prism Pod speech assets"})
        with urlopen(request, timeout=45) as source, download.open("wb") as output:
            shutil.copyfileobj(source, output)
        download.replace(local)
    with local.open("rb") as file:
        if hashlib.file_digest(file, "sha256").hexdigest() != digest:
            raise ValueError(f"Unexpected SHA256 for {local}")
    archives[filename] = local

libraries = ROOT / "app/libs"
libraries.mkdir(parents=True, exist_ok=True)
with ZipFile(archives["runtime.aar"]) as source, ZipFile(libraries / "sherpa-onnx-1.12.39-arm64.aar", "w") as output:
    for item in source.infolist():
        if not item.filename.startswith("jni/") or item.filename.startswith("jni/arm64-v8a/"):
            output.writestr(item, source.read(item))


def unpack(archive, wanted, directory):
    directory.mkdir(parents=True, exist_ok=True)
    found = set()
    with tarfile.open(archive, "r|bz2") as source:
        for member in source:
            if not member.isfile() or member.name not in wanted:
                continue
            with source.extractfile(member) as original, (directory / wanted[member.name]).open("wb") as output:
                shutil.copyfileobj(original, output)
            found.add(member.name)
    if found != set(wanted):
        raise ValueError(f"Missing speech assets from {archive}: {set(wanted) - found}")


assets = ROOT / "app/src/main/assets"
asr = "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23"
tts = "vits-icefall-zh-aishell3"
unpack(archives["asr.tar.bz2"], {
    f"{asr}/encoder-epoch-99-avg-1.int8.onnx": "encoder.int8.onnx",
    f"{asr}/decoder-epoch-99-avg-1.int8.onnx": "decoder.int8.onnx",
    f"{asr}/joiner-epoch-99-avg-1.int8.onnx": "joiner.int8.onnx",
    f"{asr}/tokens.txt": "tokens.txt",
}, assets / "voice/asr")
unpack(archives["tts.tar.bz2"], {
    f"{tts}/{file}": file for file in
    ("model.onnx", "lexicon.txt", "tokens.txt", "date.fst", "number.fst", "phone.fst")
}, assets / "voice/tts")
license_file = assets / "licenses/Sherpa-onnx-1.12.39-LICENSE.txt"
if not license_file.exists():
    license_url = "https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/v1.12.39/LICENSE"
    with urlopen(license_url, timeout=15) as response:
        license_file.write_bytes(response.read())
print("Staged sherpa-onnx 1.12.39, Zipformer int8 ASR and AISHELL-3 VITS TTS")

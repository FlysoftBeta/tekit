"""Prepare local CPU model assets for the face demo."""
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
from urllib.request import urlopen
from zipfile import ZipFile

import onnx
import torch

QUALCOMM = (
    "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/"
    "mobile_facenet/releases/v0.70.0/mobile_facenet-onnx-float.zip"
)
MINIVISION = (
    "https://raw.githubusercontent.com/minivision-ai/Silent-Face-Anti-Spoofing/"
    "b6d5f04ad78778917853b25c778acef6d5626d15/"
)
OUTPUT = Path(__file__).resolve().parents[1] / "models"


def fetch(url, digest):
    with urlopen(url, timeout=45) as response:
        data = response.read()
    if hashlib.sha256(data).hexdigest() != digest.lower():
        raise ValueError(f"Unexpected digest for {url}")
    return data


def prepare(directory):
    archive = fetch(QUALCOMM, "a768d3a279973aa366b36186f273fcfa060e8da59845fc139157d656fd7b163c")
    with ZipFile(io.BytesIO(archive)) as source:
        for name in ("face_detector", "face_recognizer"):
            folder = f"mobile_facenet-onnx-float/{name}_onnx"
            for suffix in ("onnx", "data"):
                filename = f"{name}.{suffix}"
                (directory / filename).write_bytes(source.read(f"{folder}/{filename}"))
            model = onnx.load(directory / f"{name}.onnx")
            onnx.external_data_helper.convert_model_from_external_data(model)
            onnx.checker.check_model(model)
            onnx.save_model(model, directory / f"{name}.onnx")

    source = directory / "MiniFASNet.py"
    source.write_bytes(fetch(
        MINIVISION + "src/model_lib/MiniFASNet.py",
        "e498c4ec5e1ddfaba62b941a126c19d65aa564999f3309661fe43ee8bf38acd7",
    ))
    checkpoint = fetch(
        MINIVISION + "resources/anti_spoof_models/2.7_80x80_MiniFASNetV2.pth",
        "a5eb02e1843f19b5386b953cc4c9f011c3f985d0ee2bb9819eea9a142099bec0",
    )
    spec = importlib.util.spec_from_file_location("minifasnet", source)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    model = module.MiniFASNetV2(conv6_kernel=(5, 5))
    state = torch.load(io.BytesIO(checkpoint), map_location="cpu", weights_only=True)
    model.load_state_dict({key.removeprefix("module."): value for key, value in state.items()})
    model.eval()
    torch.onnx.export(
        model, (torch.zeros(1, 3, 80, 80),), str(directory / "minifasnet.onnx"),
        input_names=["patch"], output_names=["logits"], opset_version=17, dynamo=False,
    )
    onnx.checker.check_model(directory / "minifasnet.onnx")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temporary:
        directory = Path(temporary)
        prepare(directory)
        OUTPUT.mkdir(exist_ok=True)
        for name in ("face_detector", "face_recognizer", "minifasnet"):
            (OUTPUT / f"{name}.onnx").write_bytes((directory / f"{name}.onnx").read_bytes())
    print(f"Model assets prepared in {OUTPUT}")

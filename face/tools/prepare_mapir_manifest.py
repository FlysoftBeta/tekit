"""Write a camera-relative pose manifest for an extracted MAPIR Faces archive."""
import argparse
import csv
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", type=Path)
    parser.add_argument("--pitch-sign", type=int, choices=(-1, 1), default=1)
    args = parser.parse_args()
    root = args.dataset.resolve()
    records = sorted(root.glob("*/record-*.json"))
    if not records:
        parser.error("expected one subject directory per record-*.json")

    manifest = root / "pose-manifest.tsv"
    with manifest.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow(("image", "identity", "pitch", "yaw"))
        for record in records:
            for row in json.loads(record.read_text(encoding="utf-8")):
                image = (record.parent / row["rgb_image"]).resolve()
                if not image.is_file():
                    raise ValueError(f"Missing RGB image: {image}")
                writer.writerow((image.relative_to(root).as_posix(), record.parent.name,
                                 args.pitch_sign * row["pitch"], row["yaw"]))
    print(manifest)


if __name__ == "__main__":
    main()

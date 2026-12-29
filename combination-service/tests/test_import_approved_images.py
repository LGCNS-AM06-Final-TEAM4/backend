"""Loading the reviewed card images (WBS 3.9.1)."""

import json
import zipfile
from hashlib import sha256

from scripts.import_approved_images import rows_of, sql

PNG = b"\x89PNG\r\n\x1a\n" + b"image"


def test_reviewed_images_are_imported(tmp_path):
    image = {
        "id": "0" * 20, "recipeId": "R1", "scene": "HOME_DINING", "variant": "HALLOWEEN",
        "provider": "gpu", "prompt": "it's soup", "sha256": sha256(PNG).hexdigest(), "decision": "O",
    }
    path = tmp_path / "approved.zip"
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr(f"images/{image['id']}.png", PNG)
        archive.writestr("manifest.json", json.dumps({"images": [image]}))
    with zipfile.ZipFile(path) as archive:
        [(row, name)] = rows_of(archive, "images/combination/dev/")
    assert name == f"images/{image['id']}.png"
    assert row["s3_key"] == f"images/combination/dev/approved/{image['id']}.png"
    assert (row["scene"], row["theme"], row["status"]) == ("HOME_PARTY", "HALLOWEEN", "APPROVED")
    assert "'it''s soup'" in sql([row]) and "ON CONFLICT DO NOTHING" in sql([row])

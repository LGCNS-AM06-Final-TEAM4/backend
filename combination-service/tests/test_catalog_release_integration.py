"""Opt-in local verification of the private release ZIP; never commit source data."""

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path, PurePosixPath

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.skipif(not os.environ.get("CATALOG_RELEASE_ZIP"), reason="Private release ZIP not supplied")
def test_v201_zip_validation_preparation_and_reverification():
    with tempfile.TemporaryDirectory(prefix="catalog-release-check-") as temporary:
        root = Path(temporary)
        # Avoid trusting archive paths or allowing extraction outside this owned directory.
        with zipfile.ZipFile(os.environ["CATALOG_RELEASE_ZIP"]) as archive:
            seen = set()
            for entry in archive.infolist():
                name = entry.filename.replace("\\", "/")
                parts = PurePosixPath(name).parts
                assert len(parts) == 2 and parts[0] == "dy-department-json-v2.0.1"
                assert parts[1] not in (".", "..") and ":" not in parts[1]
                assert parts[1] not in seen and not entry.is_dir()
                seen.add(parts[1])
                (root / parts[1]).write_bytes(archive.read(entry))
        manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
        assert manifest["dataset_version"] == "v2.0.1"
        assert set(manifest["files"]) == seen - {"manifest.json"}
        for name, expected in manifest["files"].items():
            raw = (root / name).read_bytes()
            assert hashlib.sha256(raw).hexdigest() == expected["sha256"]
            assert len(raw) == expected["bytes"]
        inputs = [
            "--products", str(root / "products.jsonl"),
            "--attribute-dictionary", str(root / "attribute-dictionary.json"),
            "--allergen-dictionary", str(root / "allergen-code-dictionary.json"),
            "--allergen-evidence", str(root / "allergen-evidence.jsonl"),
        ]

        def cli(script, arguments):
            result = subprocess.run(
                [sys.executable, str(ROOT / "scripts" / script), *arguments],
                capture_output=True, text=True, encoding="utf-8", check=False,
                env=os.environ | {"PYTHONIOENCODING": "utf-8"},
            )
            # Do not include captured private output in an assertion failure.
            assert result.returncode == 0, f"{script} failed with exit code {result.returncode}"
            return json.loads(result.stdout)

        summary = cli("validate_catalog.py", [*inputs, "--output", str(root / "reports")])
        assert summary["products"] == {
            "input": 14431, "loadable": 14431, "invalid": 0,
            "recommendable": 13333, "recommendation_excluded": 1098,
        }
        assert summary["sources"]["attribute_dictionary"]["records"] == 11640
        assert summary["reasons"]["recommendation_exclusions"] == {
            "product:NOT_RECOMMENDATION_CANDIDATE": 417, "product:SOLD_OUT": 681,
        }
        output = root / "batch"
        plan = cli("prepare_catalog_s3_batch.py", [
            *inputs, "--output", str(output), "--bucket", "local-verification-only",
            "--environment", "dev", "--dataset-version", "dy-department-json-v2.0.1",
        ])
        assert plan["status"] == "PREPARED_NOT_UPLOADED"
        assert plan["remoteAccessPerformed"] is False and plan["activationAllowed"] is False
        assert plan["operations"][-1]["relativePath"] == "manifest.json"
        assert cli("prepare_catalog_s3_batch.py", ["--verify-package", str(output)]) == plan
        for name in ("products.jsonl", "attribute-dictionary.json", "allergen-code-dictionary.json", "allergen-evidence.jsonl"):
            assert (output / "raw" / name).read_bytes() == (root / name).read_bytes()
        assert (output / "curated/products.jsonl").read_bytes() == (root / "products.jsonl").read_bytes()

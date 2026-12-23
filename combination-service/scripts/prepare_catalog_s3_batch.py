"""Prepare private local S3 artifacts, or verify exported receipts. Never performs an AWS call."""

import argparse
import json
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from app.data_pipeline.ingredient_aliases import dictionary_path
from app.data_pipeline.s3_catalog_batch import prepare_batch, upload_plan, upload_receipt_evidence
from app.data_pipeline.validation_pipeline import read_reference, run_validation


def demo(directory):
    source = directory / "source.jsonl"
    common = {
        "name": "가상 상품",
        "department": "TEST",
        "price_krw": 1000,
        "is_sold_out": False,
        "recommendable": True,
        "allergen_codes_contained": [],
        "allergen_codes_may_contain": [],
        "allergen_verification_status": "UNVERIFIED",
    }
    rows = [
        common | {"product_id": "0001002"},
        common | {"product_id": "0002001", "recommendable": None},
        common | {"product_id": "BAD", "price_krw": -1},
    ]
    source.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
    dictionary = directory / "allergens.json"
    dictionary.write_text('[{"code":"TEST"}]', encoding="utf-8")
    run = run_validation(source, dictionary)
    prepared = directory / "prepared"
    prepare_batch(
        source,
        run,
        {"allergen_dictionary": dictionary},
        prepared,
        bucket="synthetic-private-catalog",
        environment="dev",
        dataset_version="synthetic-v1",
        batch_id="20261223T010000Z-1234abcd",
    )
    return upload_plan(prepared)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser()
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--demo", action="store_true")
    modes.add_argument("--verify-package", type=Path)
    parser.add_argument(
        "--receipt", type=Path, help="exported uploader receipts; requires --verify-package"
    )
    parser.add_argument("--products", type=Path)
    parser.add_argument("--allergen-dictionary", type=Path)
    for name in ("attribute-dictionary", "allergen-evidence", "recipes", "ingredient-links", "ingredient-dictionary"):
        parser.add_argument("--" + name, type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--bucket")
    parser.add_argument("--environment", choices=["dev", "stage", "prod"])
    parser.add_argument("--dataset-version")
    parser.add_argument("--batch-id")
    args = parser.parse_args()
    prepare_args = (
        args.products,
        args.allergen_dictionary,
        args.attribute_dictionary,
        args.allergen_evidence,
        args.recipes,
        args.ingredient_links,
        args.ingredient_dictionary,
        args.output,
        args.bucket,
        args.environment,
        args.dataset_version,
        args.batch_id,
    )
    if ((args.demo or args.verify_package) and any(prepare_args)) or (
        args.receipt and not args.verify_package
    ):
        parser.error("Do not mix preparation inputs with demo or package verification")
    if not (args.demo or args.verify_package) and not all(
        (
            args.products,
            args.allergen_dictionary,
            args.output,
            args.bucket,
            args.environment,
            args.dataset_version,
        )
    ):
        parser.error(
            "Preparation requires products, allergen-dictionary, output, bucket, environment and dataset-version"
        )
    try:
        if args.demo:
            with tempfile.TemporaryDirectory(prefix="catalog-s3-synthetic-") as temporary:
                output = {"verificationMode": "SYNTHETIC", "uploadPlan": demo(Path(temporary))}
        elif args.verify_package:
            if args.receipt:
                receipt, _ = read_reference(args.receipt)
                output = {
                    "batchEvidence": upload_receipt_evidence(args.verify_package, receipt),
                    "remoteAccessPerformed": False,
                }
            else:
                output = upload_plan(args.verify_package)
        else:
            run = run_validation(
                args.products,
                args.allergen_dictionary,
                args.allergen_evidence,
                args.recipes,
                args.ingredient_links,
                args.ingredient_dictionary,
                attribute_dictionary_path=args.attribute_dictionary,
            )
            refs = {"allergen_dictionary": args.allergen_dictionary}
            for role in ("attribute_dictionary", "allergen_evidence", "recipes", "ingredient_links"):
                if getattr(args, role) is not None:
                    refs[role] = getattr(args, role)
            if args.ingredient_links:
                refs["ingredient_dictionary"] = args.ingredient_dictionary or dictionary_path()
            prepare_batch(
                args.products,
                run,
                refs,
                args.output,
                bucket=args.bucket,
                environment=args.environment,
                dataset_version=args.dataset_version,
                batch_id=args.batch_id,
            )
            output = upload_plan(args.output)
        print(json.dumps(output, ensure_ascii=False, indent=2))
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, OSError):
        # Private source data, filesystem paths and credentials are never printed on failure.
        print(json.dumps({"error": {"code": "CATALOG_BATCH_PREPARATION_FAILED"}}))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

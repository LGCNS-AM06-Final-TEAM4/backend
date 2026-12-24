"""Local-only WBS 2.1.9 verification. No S3 upload, DB query, HTTP call or secret loading."""

import argparse
import asyncio
import json
import sys
from copy import deepcopy
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from app.data_pipeline.candidate_verification import verify_candidate
from app.data_pipeline.load_reconciliation import LoadEvidenceError, reconcile_load
from app.data_pipeline.validation_pipeline import read_reference


def demo_inputs(case):
    fixtures = ROOT / "tests/fixtures"
    summary, _ = read_reference(fixtures / "catalog_load/validation-summary.json")
    batch, _ = read_reference(fixtures / "catalog_load/batch-evidence.json")
    fixture, _ = read_reference(fixtures / "combination/sample.json")
    calculation = deepcopy(fixture["calculationInput"])
    calculation["recipe"]["ingredients"] = [calculation["recipe"]["ingredients"][0]]
    calculation["pantrySemanticIds"] = []
    calculation["packageSpecs"] = {"0001002": calculation["packageSpecs"]["0001002"]}
    response = deepcopy(fixture["catalogResponses"]["SEM-SAMPLE-RICE"])
    response["body"]["data"]["items"] = [
        row for row in response["body"]["data"]["items"] if row["productId"] == "0001002"
    ]
    candidate = {key: batch[key] for key in ("batchId", "sourceSha256", "catalogVersion")}
    candidate.update(
        semanticId="SEM-SAMPLE-RICE",
        queryIngredient="쌀",
        sourceProductIds=["0001002"],
        response=response,
    )
    if case == "empty":
        response["body"]["data"]["items"] = []
    elif case == "not-ready":
        candidate["response"] = {
            "httpStatus": 503,
            "body": {
                "success": False,
                "data": None,
                "error": {"code": "INGREDIENT_DATA_NOT_READY"},
            },
        }
    elif case == "missing-stages":
        batch["s3"] = batch["catalogDb"] = None
    elif case == "difference":
        batch["catalogDb"].update(
            productRows=2, differenceReasons=[{"code": "IMPORT_REJECTED_ROW", "delta": -1}]
        )
    return summary, batch, candidate, calculation


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--demo", choices=["ready", "empty", "not-ready", "missing-stages", "difference"]
    )
    for name in ("summary", "batch-evidence", "candidate-evidence", "calculation-input"):
        parser.add_argument("--" + name, type=Path)
    args = parser.parse_args()
    paths = (args.summary, args.batch_evidence, args.candidate_evidence, args.calculation_input)
    if (args.demo and any(paths)) or (not args.demo and not all(paths)):
        parser.error("Use --demo OR all four local evidence file arguments")
    try:
        if args.demo:
            summary, batch, candidate, calculation = demo_inputs(args.demo)
        else:
            summary, batch, candidate, calculation = (read_reference(path)[0] for path in paths)
            if not isinstance(batch, dict) or batch.get("evidenceKind") != "LOCAL_EXPORT":
                raise LoadEvidenceError(
                    "Local evidence must declare LOCAL_EXPORT; synthetic evidence uses --demo"
                )
        reconciliation = reconcile_load(summary, batch)
        candidates = asyncio.run(verify_candidate(candidate, batch, calculation))
        output = {
            "verificationMode": batch["evidenceKind"],
            "reconciliation": reconciliation,
            "candidateVerification": candidates,
            "disclosure": {"remoteAccessPerformed": False, "productAttributesExported": False},
        }
        print(json.dumps(output, ensure_ascii=False, indent=2))
        return (
            0
            if (
                reconciliation["status"] in ("COUNTS_MATCHED", "DIFFERENCES_RECORDED")
                and candidates["status"] in ("READY_WITH_CANDIDATES", "READY_EMPTY")
            )
            else 1
        )
    except (LoadEvidenceError, ValueError, TypeError, OSError):
        # Paths, private product fields and upstream error bodies must never leak on failure.
        print(json.dumps({"error": {"code": "LOCAL_VERIFICATION_INPUT_INVALID"}}))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

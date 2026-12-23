"""Compare #103 validation counts with explicitly batch-scoped local evidence, never DB access."""

import re


class LoadEvidenceError(ValueError):
    pass


def text(value, field):
    if not isinstance(value, str) or not value.strip() or value != value.strip():
        raise LoadEvidenceError(f"Invalid {field}")
    return value


def count(value, field):
    if type(value) is not int or value < 0:
        raise LoadEvidenceError(f"Invalid {field}")
    return value


def sha256(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
        raise LoadEvidenceError("Invalid sourceSha256")
    return value


def validation_baseline(summary):
    """Reason counts are findings, except documented duplicate/unmapped row diagnostics."""
    try:
        if summary["validator_version"] != "catalog-validation-v1.1":
            raise LoadEvidenceError("Unsupported validator version; recheck the summary contract")
        products = summary["products"]
        fields = ("input", "loadable", "invalid", "recommendable", "recommendation_excluded")
        counts = {field: count(products[field], field) for field in fields}
        if counts["input"] == 0:
            raise LoadEvidenceError("The #103 validator does not accept empty product input")
        if (
            counts["input"] != counts["loadable"] + counts["invalid"]
            or counts["loadable"] != counts["recommendable"] + counts["recommendation_excluded"]
            or summary["sources"]["products"]["records"] != counts["input"]
            or type(summary["sources"]["products"]["records"]) is not int
        ):
            raise LoadEvidenceError("Validation count reconciliation failed")
        reasons, findings = {}, {}
        for category in ("errors", "recommendation_exclusions", "review_required"):
            reasons[category] = {}
            for code, value in summary["reasons"][category].items():
                # Emit only diagnostic codes, never arbitrary user content/paths.
                if not isinstance(code, str) or not re.fullmatch(r"[a-z_]+:[A-Z_0-9]+", code):
                    raise LoadEvidenceError("Invalid reason code")
                reasons[category][code] = count(value, "reason count")
            findings[category] = count(summary["finding_counts"][category], "finding count")
            if sum(reasons[category].values()) != findings[category]:
                raise LoadEvidenceError("Finding count reconciliation failed")
        duplicate_rows = reasons["errors"].get("product:DUPLICATE_PRODUCT_ID", 0)
        if duplicate_rows > counts["invalid"]:
            raise LoadEvidenceError("Duplicate rows exceed invalid product rows")
        mapping = summary["coverage"]["ingredient_mapping"]
        if mapping not in ("CHECKED", "NOT_PROVIDED"):
            raise LoadEvidenceError("Invalid ingredient mapping coverage")
        return {
            "validatorVersion": summary["validator_version"],
            "sourceSha256": sha256(summary["sources"]["products"]["sha256"]),
            "sourceRows": counts["input"],
            "loadableRows": counts["loadable"],
            "invalidProductRows": counts["invalid"],
            "recommendableProductRows": counts["recommendable"],
            "recommendationExcludedProductRows": counts["recommendation_excluded"],
            "duplicateProductRows": duplicate_rows,
            "ingredientUnmappedLinkRows": reasons["review_required"].get(
                "ingredient_link:INGREDIENT_UNMAPPED", 0
            )
            if mapping == "CHECKED"
            else None,
            "findingCounts": findings,
            "reasons": reasons,
        }
    except (KeyError, TypeError, AttributeError):
        raise LoadEvidenceError("Invalid validation summary shape") from None


def batch_identity(batch):
    try:
        kind = batch["evidenceKind"]
        if kind not in ("SYNTHETIC", "LOCAL_EXPORT"):
            raise LoadEvidenceError("Invalid evidenceKind")
        return {
            "batchId": text(batch["batchId"], "batchId"),
            "sourceSha256": sha256(batch["sourceSha256"]),
            "catalogVersion": text(batch["catalogVersion"], "catalogVersion"),
            "evidenceKind": kind,
        }
    except (KeyError, TypeError):
        raise LoadEvidenceError("Invalid batch identity") from None


def _stage(name, observed, identity, expected):
    if observed is None:
        return {
            "stage": name,
            "status": "NOT_PROVIDED",
            "expectedRows": expected,
            "observedRows": None,
            "delta": None,
            "differenceReasons": [],
        }
    try:
        if observed["scope"] != "BATCH_PRODUCT_ROWS":
            raise LoadEvidenceError(
                "Stage evidence must count product rows of this batch, not objects or DB totals"
            )
        for field in ("batchId", "sourceSha256", "catalogVersion"):
            if observed[field] != identity[field]:
                raise LoadEvidenceError(f"Stage {name} identity mismatch: {field}")
        rows = count(observed["productRows"], "productRows")
        if not isinstance(observed["differenceReasons"], list):
            raise LoadEvidenceError("differenceReasons must be an array")
        codes = []
        for reason in observed["differenceReasons"]:
            code, delta = reason["code"], reason["delta"]
            if (
                not isinstance(code, str)
                or not re.fullmatch(r"[A-Z][A-Z_0-9]*", code)
                or type(delta) is not int
            ):
                raise LoadEvidenceError("Invalid difference reason")
            codes.append({"code": code, "delta": delta})
        if len({reason["code"] for reason in codes}) != len(codes):
            raise LoadEvidenceError("Duplicate difference reason")
    except (KeyError, TypeError):
        raise LoadEvidenceError("Invalid stage evidence shape") from None
    delta = rows - expected if expected is not None else None
    explained = delta is not None and sum(reason["delta"] for reason in codes) == delta
    status = (
        "UPSTREAM_NOT_PROVIDED"
        if delta is None
        else "MATCHED"
        if delta == 0 and not codes
        else "DIFFERENCE_EXPLAINED"
        if explained
        else "DIFFERENCE_UNEXPLAINED"
    )
    return {
        "stage": name,
        "status": status,
        "expectedRows": expected,
        "observedRows": rows,
        "delta": delta,
        "differenceReasons": codes,
    }


def reconcile_load(summary, batch):
    baseline, identity = validation_baseline(summary), batch_identity(batch)
    if baseline["sourceSha256"] != identity["sourceSha256"]:
        raise LoadEvidenceError("Batch source differs from validation source")
    s3 = _stage("S3", batch.get("s3"), identity, baseline["loadableRows"])
    database = _stage("CATALOG_DB", batch.get("catalogDb"), identity, s3["observedRows"])
    stages = [s3, database]
    statuses = {stage["status"] for stage in stages}
    status = (
        "COUNTS_MATCHED"
        if statuses == {"MATCHED"}
        else "DIFFERENCES_RECORDED"
        if statuses <= {"MATCHED", "DIFFERENCE_EXPLAINED"}
        else "INCOMPLETE"
    )
    return {
        "batch": identity,
        "baseline": baseline,
        "stages": stages,
        "status": status,
        "remoteAccessPerformed": False,
        "rowIdentityVerified": False,
    }

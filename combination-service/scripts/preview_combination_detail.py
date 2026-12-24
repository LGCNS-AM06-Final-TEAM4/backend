"""Synthetic CMB-011 preview; no server, database, product dataset or Order call."""

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from app.services.combination_detail import (
    DetailAssemblyError,
    assemble_combination_detail,
    parse_detail_inputs,
)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--case",
        choices=[
            "unchanged",
            "price-change",
            "sold-out",
            "excluded",
            "unknown-price",
            "allergy-unverified",
        ],
        default="unchanged",
    )
    args = parser.parse_args()
    fixtures = ROOT / "tests/fixtures/combination"
    calculation = json.loads((fixtures / "expected.json").read_text(encoding="utf-8"))
    fixture = json.loads((fixtures / "detail_context.json").read_text(encoding="utf-8"))
    products, context = fixture["products"], fixture["context"]
    if args.case == "price-change":
        products[0]["discountPrice"] = 1200
    elif args.case == "sold-out":
        products[0].update(saleStatus="SOLD_OUT", soldOut=True)
    elif args.case == "excluded":
        context["items"][1]["excluded"] = True
        context["sliderLevels"][0]["includedItemIds"] = ["item-rice"]
        context["sliderLevels"][0]["totalAmount"] = 3000
    elif args.case == "unknown-price":
        products[0]["discountPrice"] = None
    # Every synthetic case keeps allergyChecked=false; an empty warning is NOT safety approval.
    try:
        parsed_context, parsed_products = parse_detail_inputs(context, products)
        result = assemble_combination_detail(calculation, parsed_context, parsed_products)
    except DetailAssemblyError as error:
        print(json.dumps({"error": {"code": error.code, "productId": error.product_id}}))
        return 2
    output = {
        "response": result.response.model_dump(mode="json"),
        "reviewIssues": [
            {"itemId": issue.item_id, "productId": issue.product_id, "code": issue.code}
            for issue in result.review_issues
        ],
    }
    print(json.dumps(output, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

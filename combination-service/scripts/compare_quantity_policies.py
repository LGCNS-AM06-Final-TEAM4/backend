"""Compare quantity policies on one private data file. Prints counts only, never recipe names.

python scripts/compare_quantity_policies.py --data C:/PRIVATE/generation-data.json
"""

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.services.generation_data import GenerationData, load_generation_data
from app.services.quantity_policy import CONTAINER, POLICIES


def summary(data):
    lines = [line for recipe in data.recipes for line in recipe.lines]
    counted = [line for line in lines if line.unit and CONTAINER not in line.tags]
    return {
        "usableRecipes": len(data.recipes),
        "automaticRecipes": sum(recipe.autoPick for recipe in data.recipes),
        "recipeLines": len(lines),
        "containerLines": sum(CONTAINER in line.tags for line in lines),
        "linesWithAmount": len(counted),
        "linesWithoutAmount": sum(not line.unit and CONTAINER not in line.tags for line in lines),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", required=True)
    source = load_generation_data(parser.parse_args().data).source
    print(json.dumps({
        "catalogVersion": source.catalogVersion,
        "sourceRecipes": source.sourceRecipes,
        "excludedRecipes": source.excludedRecipes,
        "policies": {policy: summary(GenerationData(source, policy)) for policy in POLICIES},
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

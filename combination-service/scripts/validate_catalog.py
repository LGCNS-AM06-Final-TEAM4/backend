"""Local pre-load validation only. No S3, database, or source data rewriting."""
import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.data_pipeline.validation_pipeline import run_validation
from app.data_pipeline.validation_reports import publish_reports


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--products', type=Path, required=True)
    parser.add_argument('--allergen-dictionary', type=Path, required=True)
    parser.add_argument('--attribute-dictionary', type=Path)
    parser.add_argument('--allergen-evidence', type=Path)
    parser.add_argument('--recipes', type=Path)
    parser.add_argument('--ingredient-links', type=Path)
    parser.add_argument('--ingredient-dictionary', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        if args.output.is_symlink():
            raise ValueError('Report output cannot be a symbolic link')
        output = args.output.resolve()
        for value in (args.products, args.allergen_dictionary, args.attribute_dictionary, args.allergen_evidence,
                      args.recipes, args.ingredient_links, args.ingredient_dictionary):
            if value is not None and value.resolve().is_relative_to(output):
                raise ValueError('Report output must not contain an input file')
        run = run_validation(args.products, args.allergen_dictionary, args.allergen_evidence,
                             args.recipes, args.ingredient_links, args.ingredient_dictionary,
                             attribute_dictionary_path=args.attribute_dictionary)
        publish_reports(run, args.output)
    except (OSError, ValueError, RuntimeError) as error:
        # Never print parsed product rows or raw JSON decoder fragments.
        print(f'Validation could not complete ({type(error).__name__}); check input/reference files and output access.', file=sys.stderr)
        return 2
    print(json.dumps(run.summary, ensure_ascii=False, sort_keys=True, indent=2))
    return 1 if run.summary['finding_counts']['errors'] else 0


if __name__ == '__main__':
    raise SystemExit(main())

"""Run an authored recipe/card/CAT-I02 contract fixture, without external calls."""
import argparse
import asyncio
from decimal import Decimal
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.services.combination_calculator import calculate_combination
from app.services.combination_catalog import SampleCandidateProvider
from app.services.combination_models import parse_calculation_input


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--fixture', type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        data = json.loads(args.fixture.read_text(encoding='utf-8'), parse_float=Decimal)
        request = parse_calculation_input(data['calculationInput'])
        responses = data['catalogResponses']
        if not isinstance(responses, dict):
            raise ValueError('catalogResponses must be an object')
        result = asyncio.run(calculate_combination(request, SampleCandidateProvider(responses)))
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f'Invalid fixture input ({type(error).__name__}).', file=sys.stderr)
        return 2
    print(json.dumps(result, ensure_ascii=False, sort_keys=True, indent=2))
    return {'SUCCEEDED': 0, 'PARTIAL': 1, 'FAILED': 2}[result['status']]


if __name__ == '__main__':
    raise SystemExit(main())

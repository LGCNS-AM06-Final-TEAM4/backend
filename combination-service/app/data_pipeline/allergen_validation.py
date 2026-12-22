"""Check existing code/evidence links; do not infer or approve allergen safety."""
from app.data_pipeline.product_validation import valid_id
from app.data_pipeline.validation_models import Finding


def allergen_codes(dictionary):
    if not isinstance(dictionary, list) or not dictionary:
        raise ValueError('Allergen dictionary must be a non-empty array')
    codes = set()
    for entry in dictionary:
        if not isinstance(entry, dict) or not valid_id(entry.get('code')) or entry['code'] in codes:
            raise ValueError('Allergen dictionary contains an invalid or duplicate code')
        codes.add(entry['code'])
    return codes


def evidence_index(rows, known_codes, product_ids):
    index = set()
    reviews = []
    for row in rows:
        entry = row.value
        if entry is None or row.error:
            reviews.append(Finding('allergen_evidence', row.line, row.error or 'INVALID_RECORD'))
            continue
        product_id, role, codes = entry.get('product_id'), entry.get('role'), entry.get('codes')
        valid = (valid_id(product_id) and role in ('CONTAINED', 'MAY_CONTAIN')
                 and isinstance(codes, list) and bool(codes)
                 and all(isinstance(code, str) and code in known_codes for code in codes)
                 and isinstance(entry.get('text'), str) and bool(entry['text'].strip()))
        if not valid:
            reviews.append(Finding('allergen_evidence', row.line, 'INVALID_ALLERGEN_EVIDENCE',
                product_id=product_id if isinstance(product_id, str) else None))
        elif product_id not in product_ids:
            reviews.append(Finding('allergen_evidence', row.line, 'ORPHAN_ALLERGEN_EVIDENCE', product_id=product_id))
        else:
            for code in codes:
                index.add((product_id, role, code))
    return index, reviews


def validate_allergens(product, result, known_codes, evidence, evidence_provided):
    def add(target, code, field=None):
        finding = Finding('product', result.source_line, code, field, result.product_id)
        if finding not in target:
            target.append(finding)

    declarations = 0
    for field, role in [('allergen_codes_contained', 'CONTAINED'), ('allergen_codes_may_contain', 'MAY_CONTAIN')]:
        codes = product.get(field)
        if not isinstance(codes, list) or any(not isinstance(code, str) or code not in known_codes for code in codes):
            add(result.errors, 'INVALID_ALLERGEN_CODE_REFERENCE', field)
            continue
        if len(codes) != len(set(codes)):
            add(result.errors, 'DUPLICATE_ALLERGEN_CODE', field)
        declarations += len(codes)
        if any((result.product_id, role, code) not in evidence for code in codes):
            add(result.review_required, 'ALLERGEN_EVIDENCE_MISSING', field)
    if not evidence_provided:
        add(result.review_required, 'ALLERGEN_EVIDENCE_NOT_PROVIDED')
    if not declarations:
        add(result.review_required, 'ALLERGEN_NO_DECLARATION')
    # Matching label evidence is traceability, not an independent safety check.
    add(result.review_required, 'ALLERGEN_SAFETY_NOT_VERIFIED')

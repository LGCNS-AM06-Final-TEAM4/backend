"""Project candidate eligibility is separate from source approval and preferences."""

def is_candidate(product):
    # Either sold-out alias wins if source and API fields disagree.
    for field in ('is_sold_out', 'soldOut', 'recommendable', 'project_candidate_eligible'):
        if product.get(field) is not None and not isinstance(product[field], bool):
            raise ValueError(f'{field} must be boolean or null')
    if any(product.get(field) is True for field in ('is_sold_out', 'soldOut')) or product.get('recommendable') is False:
        return False
    return product.get('recommendable') is True or product.get('project_candidate_eligible') is True

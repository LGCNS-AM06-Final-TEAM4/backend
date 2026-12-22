"""Project candidate eligibility is separate from source approval and preferences."""

def is_candidate(product):
    if product.get('is_sold_out') is True or product.get('recommendable') is False:
        return False
    return product.get('recommendable') is True or product.get('project_candidate_eligible') is True

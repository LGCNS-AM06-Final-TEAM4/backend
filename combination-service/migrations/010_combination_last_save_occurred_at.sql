ALTER TABLE combination.combination_detail
    ADD COLUMN IF NOT EXISTS last_save_occurred_at TIMESTAMPTZ NULL;

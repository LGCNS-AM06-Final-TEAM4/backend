BEGIN;
CREATE TABLE combination.ai_call_log (
 request_id varchar(36) PRIMARY KEY, model varchar(255) NOT NULL,
 input_tokens integer, output_tokens integer, latency_ms integer NOT NULL,
 cost_usd double precision, status varchar(16) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now()
);
COMMIT;

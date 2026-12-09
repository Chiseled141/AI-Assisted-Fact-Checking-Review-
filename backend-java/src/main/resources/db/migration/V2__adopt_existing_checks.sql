ALTER TABLE checks ADD COLUMN IF NOT EXISTS runner varchar(8) DEFAULT 'python' NOT NULL;
ALTER TABLE checks ADD COLUMN IF NOT EXISTS worker_started_at timestamptz;
CREATE INDEX IF NOT EXISTS ix_checks_runner_status_created ON checks (runner, status, created_at);

-- Work in the former Python process cannot resume. Saved review state is still available to Java.
UPDATE checks
SET status = 'failed',
    error_message = 'The server restarted while this check was running.',
    updated_at = now(),
    progress = (SELECT coalesce(json_agg(CASE WHEN task->>'status' = 'running'
        THEN (task::jsonb || jsonb_build_object('status', 'failed',
            'summary', 'The server restarted while this check was running.', 'finishedAt', now()))::json
        ELSE task END), '[]'::json)
        FROM json_array_elements(coalesce(nullif(progress::text, 'null'), '[]')::json) task)
WHERE runner = 'python' AND status IN ('queued', 'extracting', 'retrieving', 'assessing');

CREATE INDEX personal_tasks_unplanned_page_idx ON personal_tasks (owner_id, (completed_at IS NOT NULL), created_at, id)
WHERE deleted_at IS NULL AND planned_date IS NULL AND due_at IS NULL;

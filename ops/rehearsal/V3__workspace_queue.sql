CREATE INDEX investigations_workspace_queue
    ON investigations (workspace, created_at DESC, id ASC);

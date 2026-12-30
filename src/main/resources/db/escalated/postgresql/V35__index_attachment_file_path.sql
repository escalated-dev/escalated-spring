-- The data retention purge looks up which attachments use a file.
CREATE INDEX idx_escalated_attachments_file_path ON escalated_attachments (file_path);

ALTER TABLE studio_export_job DROP CONSTRAINT studio_export_job_format_check;
ALTER TABLE studio_export_job ADD CONSTRAINT studio_export_job_format_check CHECK (format IN ('MP4_9_16','PNG'));

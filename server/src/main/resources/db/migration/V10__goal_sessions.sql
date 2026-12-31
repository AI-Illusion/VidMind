-- Apply with old consumers stopped. Preserve source media and valid media-level ASR/OCR.
DELETE FROM analysis_requests;
DELETE FROM analysis_runs;
DELETE FROM failed_analysis_tasks;
DELETE FROM agent_checkpoints WHERE checkpoint_key LIKE 'goal:%'
   OR checkpoint_key LIKE 'previous:%' OR checkpoint_key LIKE 'revision:%';
-- The current keys include the ASR/OCR model signature. Unsigned material is unreachable.
DELETE FROM agent_checkpoints WHERE checkpoint_key='media:context'
   OR checkpoint_key LIKE 'media:chunks:v2:%'
   OR (checkpoint_key LIKE 'media:chunks:v3:%' AND LENGTH(checkpoint_key)=80);
DELETE stage FROM agent_checkpoints stage
  LEFT JOIN agent_checkpoints ctx ON ctx.media_id=stage.media_id AND ctx.checkpoint_key LIKE 'media:context:%'
  WHERE stage.checkpoint_key='media:stage' AND ctx.media_id IS NULL;
DELETE FROM document_versions WHERE schema_version NOT LIKE 'agent5%';
UPDATE media_files SET ai_summary=NULL WHERE ai_summary IS NOT NULL;
ALTER TABLE failed_analysis_tasks DROP COLUMN mode;
ALTER TABLE analysis_runs MODIFY steering MEDIUMTEXT NOT NULL,
  ADD COLUMN control VARCHAR(12) NOT NULL DEFAULT 'RUN',
  ADD COLUMN execution_deadline BIGINT NULL;
CREATE TABLE agent_history (
 media_id BIGINT NOT NULL, session_id CHAR(36) CHARACTER SET ascii NOT NULL,
 step_no BIGINT NOT NULL, tool VARCHAR(64) NOT NULL, content LONGTEXT NOT NULL,
 PRIMARY KEY (media_id, session_id, step_no),
 FOREIGN KEY (media_id) REFERENCES media_files(id) ON DELETE CASCADE
) ENGINE=InnoDB;

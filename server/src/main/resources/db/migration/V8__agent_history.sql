CREATE TABLE analysis_requests (
 user_id BIGINT NOT NULL,
 request_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 task_key VARCHAR(128) CHARACTER SET ascii NOT NULL,
 run_id CHAR(36) CHARACTER SET ascii NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(user_id,request_id),
 KEY request_expiry(created_at)
) ENGINE=InnoDB;

CREATE TABLE document_versions (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 media_id BIGINT NOT NULL,
 goal_hash CHAR(64) NOT NULL,
 schema_version VARCHAR(40) NOT NULL,
 run_id CHAR(36) NOT NULL UNIQUE,
 title VARCHAR(200) NOT NULL,
 markdown LONGTEXT NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY document_history(media_id,goal_hash,id)
) ENGINE=InnoDB;

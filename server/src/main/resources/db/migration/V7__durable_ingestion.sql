ALTER TABLE media_uploads
 ADD filename VARCHAR(255),
 ADD byte_size BIGINT,
 ADD manifest_sha CHAR(64),
 ADD abandoned BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE upload_parts (
 upload_id CHAR(36) NOT NULL,
 part_index INT NOT NULL,
 sha256 CHAR(64) NOT NULL,
 ready BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(upload_id,part_index),
 FOREIGN KEY(upload_id) REFERENCES media_uploads(upload_id) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE TABLE media_assets (
 sha256 CHAR(64) PRIMARY KEY,
 file_path TEXT NOT NULL,
 ref_count BIGINT NOT NULL
) ENGINE=InnoDB;

CREATE TABLE link_imports (
 id CHAR(36) PRIMARY KEY,
 user_id BIGINT NOT NULL,
 source_url TEXT,
 media_id BIGINT,
 state VARCHAR(16) NOT NULL,
 attempt INT NOT NULL DEFAULT 0,
 due DATETIME(3) NOT NULL,
 KEY import_due(state,due)
) ENGINE=InnoDB;

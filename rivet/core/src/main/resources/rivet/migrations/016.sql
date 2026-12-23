CREATE TABLE IF NOT EXISTS studio_project_parts (
 project UUID NOT NULL REFERENCES studio_projects(id) ON DELETE CASCADE,
 part INTEGER NOT NULL CHECK (part >= 0),
 data BYTEA NOT NULL CHECK (octet_length(data) BETWEEN 1 AND 16384),
 PRIMARY KEY (project,part)
);

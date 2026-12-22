CREATE TABLE IF NOT EXISTS studio_projects (
 id UUID PRIMARY KEY,
 owner UUID NOT NULL,
 revision BIGINT NOT NULL CHECK (revision > 0),
 name VARCHAR(96) NOT NULL,
 body TEXT NOT NULL CHECK (octet_length(body) <= 7400)
);
CREATE INDEX IF NOT EXISTS studio_owner ON studio_projects(owner,id);

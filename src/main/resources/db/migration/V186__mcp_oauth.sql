CREATE TABLE mcp_client (
    client_id VARCHAR(64) PRIMARY KEY,
    secret_hash CHAR(64) NOT NULL,
    updated_at BIGINT NOT NULL
);
CREATE TABLE mcp_grant (
    grant_id CHAR(64) PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL,
    owner_name VARCHAR(64) NOT NULL,
    resource_url VARCHAR(512) NOT NULL,
    redirect_uri VARCHAR(1024) NOT NULL,
    scopes VARCHAR(256) NOT NULL,
    challenge VARCHAR(128) NOT NULL,
    code_hash CHAR(64) UNIQUE,
    access_hash CHAR(64) UNIQUE,
    refresh_hash CHAR(64) UNIQUE,
    access_until BIGINT NOT NULL DEFAULT 0,
    valid_until BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);
CREATE TABLE mcp_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_at BIGINT NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    owner_name VARCHAR(64) NOT NULL
);

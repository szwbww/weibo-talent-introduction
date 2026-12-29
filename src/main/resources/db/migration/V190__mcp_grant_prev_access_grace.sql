-- V190 MCP OAuth 刷新宽限期：保留上一代 access_token 短时宽限，避免分布式客户端并发/提前刷新触发 401
ALTER TABLE mcp_grant ADD COLUMN prev_access_hash CHAR(64) UNIQUE NULL AFTER access_hash;
ALTER TABLE mcp_grant ADD COLUMN prev_access_until BIGINT NOT NULL DEFAULT 0 AFTER access_until;

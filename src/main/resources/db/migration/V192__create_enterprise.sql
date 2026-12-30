-- 企业库主表（轻量企业匹配库：省/市/区、自定义标签、双类带权重企业词云、配合状态、备注）
CREATE TABLE enterprise (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(200) NOT NULL,
    province VARCHAR(64) NOT NULL DEFAULT '',
    city VARCHAR(64) NOT NULL DEFAULT '',
    district VARCHAR(64) NOT NULL DEFAULT '',
    zone VARCHAR(64) NOT NULL DEFAULT '',
    tags_json TEXT NOT NULL,
    word_cloud_json TEXT NOT NULL,
    rd_summary VARCHAR(500) NOT NULL DEFAULT '',
    profile TEXT NOT NULL,
    cooperation_status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    remark TEXT NOT NULL,
    source_batch VARCHAR(128) NOT NULL DEFAULT '',
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_enterprise_name (name),
    KEY idx_enterprise_region (province, city, district),
    KEY idx_enterprise_status (cooperation_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

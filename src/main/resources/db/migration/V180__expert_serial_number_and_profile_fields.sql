-- 专家序号（按大洲独立自增，2000 起）与专家人工资料新增国籍/关键词字段。
ALTER TABLE expert_manual_profile
    ADD COLUMN nationality VARCHAR(200) NULL AFTER source_country,
    ADD COLUMN keyword VARCHAR(1000) NULL AFTER nationality;

CREATE TABLE expert_serial_sequence (
    continent_prefix CHAR(1) NOT NULL,
    next_seq INT NOT NULL DEFAULT 2000,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (continent_prefix)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO expert_serial_sequence (continent_prefix, next_seq, updated_at) VALUES
    ('A', 2000, '2026-11-27 00:00:00.000'),
    ('E', 2000, '2026-11-27 00:00:00.000'),
    ('N', 2000, '2026-11-27 00:00:00.000'),
    ('S', 2000, '2026-11-27 00:00:00.000'),
    ('F', 2000, '2026-11-27 00:00:00.000'),
    ('O', 2000, '2026-11-27 00:00:00.000');

CREATE TABLE expert_serial_number (
    expert_key VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    serial_code VARCHAR(32) COLLATE utf8mb4_bin NOT NULL,
    continent_prefix CHAR(1) NULL,
    seq_num INT NULL,
    assign_source VARCHAR(32) NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    PRIMARY KEY (expert_key),
    UNIQUE KEY uk_expert_serial_code (serial_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 条件回填《有效·已邀约专家总表（44人）》既有序号：仅当对应专家已在 expert_contact 中存在时写入，
-- 保持空库测试集纯净无种子行，同时生产/预发库在迁移后即刻与 44 人总表一致。
INSERT INTO expert_serial_number (
    expert_key, serial_code, continent_prefix, seq_num, assign_source, updated_by, updated_at
)
SELECT v.expert_key, v.serial_code, v.continent_prefix, v.seq_num, 'BACKFILL', 'system', '2026-11-27 00:00:00.000'
FROM (
    SELECT '0000-0003-2829-3645' AS expert_key, 'A2000' AS serial_code, 'A' AS continent_prefix, 2000 AS seq_num
    UNION ALL SELECT '0000-0001-9514-4311', 'A2001', 'A', 2001
    UNION ALL SELECT '0000-0002-6412-9466', 'A2002', 'A', 2002
    UNION ALL SELECT '0000-0001-5055-7964', 'A2003', 'A', 2003
    UNION ALL SELECT 'EMAIL-f3e8c3be9afe7ed9599', 'A2004', 'A', 2004
    UNION ALL SELECT 'EMAIL-7ff80a4eae21914eb26', 'A2005', 'A', 2005
    UNION ALL SELECT 'EMAIL-e87cfdc5208a70fcd03', 'A2006', 'A', 2006
    UNION ALL SELECT 'EMAIL-778fef1b4354502b0c4', 'A2007', 'A', 2007
    UNION ALL SELECT '0000-0002-2864-2609', 'A2008', 'A', 2008
    UNION ALL SELECT 'EMAIL-327d35597d4e867e7f1', 'A2009', 'A', 2009
    UNION ALL SELECT 'EMAIL-ecd68996d511e71cf64', 'A2010', 'A', 2010
    UNION ALL SELECT 'EMAIL-4f12b2f9d0fecc6f1c0', 'A2011', 'A', 2011
    UNION ALL SELECT '0000-0002-6382-7334', 'E2000', 'E', 2000
    UNION ALL SELECT '0000-0003-2714-6627', 'E2001', 'E', 2001
    UNION ALL SELECT 'EMAIL-52163917da80720b0cc', 'E2002', 'E', 2002
    UNION ALL SELECT 'EMAIL-c6e2a0017b5e6dc8ad2', 'E2003', 'E', 2003
    UNION ALL SELECT 'EMAIL-f4355ec915dbdf32cbc', 'E2004', 'E', 2004
    UNION ALL SELECT 'EMAIL-f0ef0e9d78ec4c29ae7', 'E2005', 'E', 2005
    UNION ALL SELECT 'EMAIL-arossily1@gmail.com', 'E2006', 'E', 2006
    UNION ALL SELECT 'EMAIL-22578c54bf16fb86a20', 'E2007', 'E', 2007
    UNION ALL SELECT 'EMAIL-862c9b4dc57822f16d1', 'E2008', 'E', 2008
    UNION ALL SELECT 'EMAIL-b3aaeb9436d74ca14b6', 'E2009', 'E', 2009
    UNION ALL SELECT 'EMAIL-231631bb466c552a1b2', 'E2010', 'E', 2010
    UNION ALL SELECT 'EMAIL-cff866255d03dc64cf3', 'E2011', 'E', 2011
    UNION ALL SELECT 'EMAIL-56d31e8d2e3b3569143', 'E2012', 'E', 2012
    UNION ALL SELECT 'EMAIL-7f3c8ee27ebe953346f', 'E2013', 'E', 2013
    UNION ALL SELECT 'EMAIL-a83b9ac685d82825e5b', 'E2014', 'E', 2014
    UNION ALL SELECT 'EMAIL-c6ea9ca7f0d440d6fc9', 'E2015', 'E', 2015
    UNION ALL SELECT 'EMAIL-1be52d123370514cc0d', 'E2016', 'E', 2016
    UNION ALL SELECT 'EMAIL-dfee8ce57af5aa76d63', 'N2000', 'N', 2000
    UNION ALL SELECT 'EMAIL-618b1b9e6e045791b22', 'N2001', 'N', 2001
    UNION ALL SELECT 'EMAIL-282cd77665c723c2081', 'N2002', 'N', 2002
    UNION ALL SELECT 'EMAIL-c0d6fffc4d2559b2211', 'N2003', 'N', 2003
    UNION ALL SELECT 'EMAIL-84e8c7f849896440619', 'N2004', 'N', 2004
    UNION ALL SELECT '0000-0001-6651-9591', 'S2000', 'S', 2000
    UNION ALL SELECT '0000-0002-1896-1745', 'S2001', 'S', 2001
    UNION ALL SELECT '0000-0001-5833-1775', 'S2002', 'S', 2002
    UNION ALL SELECT 'EMAIL-9052e9b092d717d0d38', 'S2003', 'S', 2003
    UNION ALL SELECT 'EMAIL-fe009c74eadd08ec20f', 'S2004', 'S', 2004
    UNION ALL SELECT 'EMAIL-5cfc45f1a1209fa28f1', 'S2005', 'S', 2005
    UNION ALL SELECT '0000-0003-0744-8564', 'F2000', 'F', 2000
    UNION ALL SELECT '0000-0001-7742-5195', 'F2001', 'F', 2001
    UNION ALL SELECT 'EMAIL-65d64c339b020ef2d59', 'F2002', 'F', 2002
    UNION ALL SELECT 'EMAIL-a9d259221440f1d9a20', 'O2000', 'O', 2000
) v
WHERE EXISTS (
    SELECT 1 FROM expert_contact ec WHERE UPPER(TRIM(ec.orcid_id)) = UPPER(v.expert_key)
);

UPDATE expert_serial_sequence s
JOIN (
    SELECT continent_prefix, MAX(seq_num) + 1 AS target_next
    FROM expert_serial_number
    WHERE continent_prefix IS NOT NULL AND seq_num IS NOT NULL
    GROUP BY continent_prefix
) m ON m.continent_prefix = s.continent_prefix
SET s.next_seq = GREATEST(s.next_seq, m.target_next);

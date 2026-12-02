ALTER TABLE mail_record
    ADD COLUMN cc_recipients TEXT NULL COMMENT '出站邮件抄送地址 JSON 数组（空时为 NULL）';

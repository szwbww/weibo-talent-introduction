-- 专家人工档案新增「与中国联系」字段（来华访问、在华任职/求学、与中国企业/高校合作或合著等），供列表展示与 Excel 导出。
ALTER TABLE expert_manual_profile
    ADD COLUMN china_connections VARCHAR(2000) NULL AFTER pre_china_organization;

-- V187 会议日历专家确认状态（自动 RSVP 回执 + 运营手动确认）
ALTER TABLE meeting_calendar_event
    ADD COLUMN confirmation_status VARCHAR(16) NOT NULL DEFAULT 'PENDING' AFTER status,
    ADD COLUMN confirmation_source VARCHAR(16) NULL AFTER confirmation_status,
    ADD COLUMN confirmed_at DATETIME(6) NULL AFTER confirmation_source,
    ADD COLUMN confirmed_by VARCHAR(64) NULL AFTER confirmed_at;

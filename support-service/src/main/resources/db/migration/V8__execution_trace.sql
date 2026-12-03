CREATE TABLE support_trace_event (
    execution_id VARCHAR(36) NOT NULL,
    ordinal_no INTEGER NOT NULL,
    conversation_id VARCHAR(36) NOT NULL,
    message_id VARCHAR(36),
    operation_id VARCHAR(36),
    event_type VARCHAR(32) NOT NULL,
    detail_code VARCHAR(40) NOT NULL,
    elapsed_ms BIGINT NOT NULL,
    input_tokens INTEGER NOT NULL,
    output_tokens INTEGER NOT NULL,
    item_count INTEGER NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (execution_id, ordinal_no)
);
CREATE INDEX idx_trace_conversation ON support_trace_event(conversation_id, created_at);
CREATE INDEX idx_trace_retention ON support_trace_event(created_at);

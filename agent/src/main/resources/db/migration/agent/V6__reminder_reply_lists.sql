CREATE TABLE reminder_reply_lists (
    user_id bigint NOT NULL,
    telegram_message_id bigint NOT NULL,
    items jsonb NOT NULL,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, telegram_message_id)
);

CREATE INDEX reminder_reply_lists_created ON reminder_reply_lists(created_at);

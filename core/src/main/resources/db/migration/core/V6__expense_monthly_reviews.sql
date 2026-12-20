alter table expense_accounts add column members_changed_at timestamptz;

create table expense_monthly_reviews (
    user_id      bigint not null,
    account_id   bigint not null,
    due_at       timestamptz not null,
    delivered_at timestamptz,
    answered_at  timestamptz,
    message_id   bigint,
    retry_after  timestamptz,
    primary key (user_id, account_id),
    foreign key (user_id, account_id) references expense_accounts (user_id, id) on delete cascade
);

create index expense_monthly_reviews_due_idx on expense_monthly_reviews (due_at, user_id, account_id)
    where delivered_at is null and answered_at is null;

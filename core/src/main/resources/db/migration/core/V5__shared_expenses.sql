create table expense_accounts (
    id                   bigint generated always as identity primary key,
    user_id              bigint not null references users (id) on delete cascade,
    name                 text not null check (btrim(name) <> ''),
    timezone             text not null,
    created_at           timestamptz not null,
    archived_at          timestamptz check (archived_at >= created_at),
    version              bigint not null default 0 check (version >= 0),
    owner_participant_id bigint,
    unique (user_id, id)
);

create index expense_accounts_active_idx on expense_accounts (user_id, id) where archived_at is null;
create index expense_accounts_archive_idx on expense_accounts (user_id, archived_at desc, id desc) where archived_at is not null;

create table expense_participants (
    id         bigint generated always as identity primary key,
    user_id    bigint not null,
    account_id bigint not null,
    name       text not null check (btrim(name) <> ''),
    position   integer not null check (position between 0 and 29),
    active     boolean not null default true,
    unique (user_id, account_id, id),
    unique (user_id, account_id, position),
    foreign key (user_id, account_id) references expense_accounts (user_id, id) on delete cascade
);

alter table expense_accounts add constraint expense_accounts_owner_participant_fk
    foreign key (user_id, id, owner_participant_id) references expense_participants (user_id, account_id, id)
    deferrable initially deferred;

create table expense_categories (
    id              bigint generated always as identity primary key,
    user_id         bigint not null,
    account_id      bigint not null,
    name            text not null check (btrim(name) <> ''),
    normalized_name text not null check (normalized_name <> ''),
    unique (user_id, account_id, id),
    unique (user_id, account_id, normalized_name),
    foreign key (user_id, account_id) references expense_accounts (user_id, id) on delete cascade
);

create table expense_purchases (
    id              bigint generated always as identity primary key,
    user_id         bigint not null,
    account_id      bigint not null,
    occurred_on     date not null,
    description     text not null check (btrim(description) <> ''),
    payer_id        bigint not null,
    category_id     bigint,
    amount_basis    text not null check (amount_basis in ('TOTAL', 'PER_PARTICIPANT')),
    amount_kopecks  bigint not null check (amount_kopecks > 0),
    voided          boolean not null default false,
    unique (user_id, account_id, id),
    foreign key (user_id, account_id) references expense_accounts (user_id, id) on delete cascade,
    foreign key (user_id, account_id, payer_id) references expense_participants (user_id, account_id, id)
        deferrable initially deferred,
    foreign key (user_id, account_id, category_id) references expense_categories (user_id, account_id, id)
        deferrable initially deferred
);

create index expense_purchases_date_idx on expense_purchases (user_id, account_id, occurred_on desc, id desc);
create index expense_purchases_payer_idx on expense_purchases (user_id, account_id, payer_id, occurred_on desc, id desc);
create index expense_purchases_category_idx on expense_purchases (user_id, account_id, category_id, occurred_on desc, id desc);

create table expense_shares (
    user_id        bigint not null,
    account_id     bigint not null,
    purchase_id    bigint not null,
    participant_id bigint not null,
    kopecks        bigint not null check (kopecks >= 0),
    primary key (user_id, account_id, purchase_id, participant_id),
    foreign key (user_id, account_id, purchase_id) references expense_purchases (user_id, account_id, id) on delete cascade,
    foreign key (user_id, account_id, participant_id) references expense_participants (user_id, account_id, id)
        deferrable initially deferred
);

create index expense_shares_participant_idx on expense_shares (user_id, account_id, participant_id, purchase_id);

create table expense_repayments (
    id           bigint generated always as identity primary key,
    user_id      bigint not null,
    account_id   bigint not null,
    occurred_on  date not null,
    from_id      bigint not null,
    to_id        bigint not null,
    kopecks      bigint not null check (kopecks > 0),
    voided       boolean not null default false,
    check (from_id <> to_id),
    foreign key (user_id, account_id) references expense_accounts (user_id, id) on delete cascade,
    foreign key (user_id, account_id, from_id) references expense_participants (user_id, account_id, id)
        deferrable initially deferred,
    foreign key (user_id, account_id, to_id) references expense_participants (user_id, account_id, id)
        deferrable initially deferred
);

create index expense_repayments_date_idx on expense_repayments (user_id, account_id, occurred_on desc, id desc);
create index expense_repayments_from_idx on expense_repayments (user_id, account_id, from_id, occurred_on desc, id desc);
create index expense_repayments_to_idx on expense_repayments (user_id, account_id, to_id, occurred_on desc, id desc);

alter table expense_purchases
    drop constraint expense_purchases_amount_kopecks_check,
    add constraint expense_purchases_amount_kopecks_check check (amount_kopecks >= 0);

-- Withholding tax on payouts (ADR 0003). Finance records the payee's tax residency when verifying a beneficiary;
-- a payout stores its gross (amount_minor), the tax withheld and the net actually sent.

set local lock_timeout = '5s';

alter table payments.beneficiaries add column tax_residency text check (tax_residency in ('RESIDENT', 'NON_RESIDENT'));

alter table payments.payouts add column withholding_minor bigint check (withholding_minor is null or withholding_minor >= 0);
alter table payments.payouts add column net_minor bigint check (net_minor is null or net_minor > 0);
alter table payments.payouts add constraint ck_payout_net check (
    net_minor is null or (withholding_minor is not null and net_minor + withholding_minor = amount_minor)) not valid;
alter table payments.payouts validate constraint ck_payout_net;

-- Validates the widened order-status constraint added NOT VALID by V21.
alter table ticketing.orders validate constraint ck_orders_status;

-- coinstar wallet initial schema. Targets PostgreSQL 19.
-- Columns match the row classes in persistence/Entities.scala.

CREATE TABLE wallets (
  id            UUID        PRIMARY KEY,
  user_id       UUID        NOT NULL,
  asset         TEXT        NOT NULL CONSTRAINT ck_wallets_asset CHECK (asset IN ('USD', 'BTC')),
  balance_minor BIGINT      NOT NULL CONSTRAINT ck_wallets_balance CHECK (balance_minor >= 0),
  version       BIGINT      NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL,
  -- Also serves "wallets of a user", and is what WalletRepo.createIfMissing conflicts on.
  CONSTRAINT uq_wallets_user_asset UNIQUE (user_id, asset)
);

CREATE TABLE ledger_txs (
  id         UUID        PRIMARY KEY,
  user_id    UUID        NOT NULL,
  kind       TEXT        NOT NULL,
  created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE ledger_entries (
  id          UUID        PRIMARY KEY,
  tx_id       UUID        NOT NULL REFERENCES ledger_txs (id),
  wallet_id   UUID        NOT NULL REFERENCES wallets (id),
  asset       TEXT        NOT NULL,
  delta_minor BIGINT      NOT NULL CONSTRAINT ck_ledger_delta_nonzero CHECK (delta_minor <> 0),
  created_at  TIMESTAMPTZ NOT NULL
);

CREATE TABLE kiosk_vouchers (
  code         TEXT        PRIMARY KEY,
  asset        TEXT        NOT NULL CONSTRAINT ck_vouchers_asset CHECK (asset IN ('USD', 'BTC')),
  amount_minor BIGINT      NOT NULL CONSTRAINT ck_vouchers_amount CHECK (amount_minor > 0),
  expires_at   TIMESTAMPTZ NOT NULL,
  redeemed_by  UUID,
  redeemed_at  TIMESTAMPTZ,
  CONSTRAINT ck_vouchers_redeemed CHECK ((redeemed_by IS NULL) = (redeemed_at IS NULL))
);

CREATE TABLE idempotency_keys (
  user_id       UUID        NOT NULL,
  idem_key      TEXT        NOT NULL,
  request_hash  TEXT        NOT NULL,
  response_json TEXT        NOT NULL, -- empty only inside the transaction that claimed the key
  created_at    TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (user_id, idem_key)
);

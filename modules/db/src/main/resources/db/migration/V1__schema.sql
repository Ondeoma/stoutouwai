-- stoutouwai のスキーマ
-- 適用済みのマイグレーションは書き換えないこと。変更は新しい番号の V<n>__*.sql を追加する。

-- ------------------------------------------------------------------ ユーザー・認証

create table app_user (
  id            uuid primary key,
  sub           text not null unique,            -- OIDC の sub
  name          text not null,
  email         text,
  avatar_url    text,                            -- IdP（sruru）で登録したアイコン。ログインのたびに写す（外されたら外す）
  is_admin      boolean not null default false,  -- 画面で付けた管理者権限（ADMIN_GROUPS の所属者は別途管理者）
  disabled      boolean not null default false,
  timezone      text not null default 'Asia/Tokyo',
  created_at    timestamptz not null default now(),
  last_login_at timestamptz
);

create table user_group (
  id   uuid primary key,
  name text not null unique
);

create table group_member (
  group_id uuid not null references user_group(id) on delete cascade,
  user_id  uuid not null references app_user(id) on delete cascade,
  primary key (group_id, user_id)
);

-- セッションは DB に置く（複数ノードのどこに来てもよい）
create table session (
  token_hash bytea primary key,
  user_id    uuid not null references app_user(id) on delete cascade,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  id_token   text                                -- IdP からもログアウトするときに渡す id_token_hint（OIDC でログインしたセッションだけ）
);
create index session_expires_idx on session (expires_at);

-- OIDC のログイン途中の状態（複数ノードのどこに戻ってきてもよいよう DB に置く）
create table login_state (
  state      text primary key,
  verifier   text not null,
  nonce      text not null,
  return_to  text not null default '/',
  created_at timestamptz not null default now()
);

create table api_key (
  id           uuid primary key,
  user_id      uuid not null references app_user(id) on delete cascade,
  name         text not null,
  prefix       text not null,                    -- 画面に出す先頭部分（stoutouwai_xxxx）
  key_hash     bytea not null unique,
  scopes       text[] not null,                  -- read / write / admin
  created_at   timestamptz not null default now(),
  expires_at   timestamptz,
  last_used_at timestamptz,
  revoked_at   timestamptz
);
create index api_key_user_idx on api_key (user_id);

-- ------------------------------------------------------------------ 金庫・シークレット

-- 金庫. 金庫の鍵（DEK）は親鍵（MASTER_KEY）で暗号化して置く（kek_id はその親鍵の指紋. 親鍵を入れ替えたら起動時に暗号化し直す）
create table vault (
  id          uuid primary key,
  name        text not null check (name ~ '^[a-z0-9][a-z0-9-]{0,62}$'),
  description text not null default '',
  dek_enc     bytea not null,
  kek_id      text not null,
  created_by  uuid references app_user(id) on delete set null,
  created_at  timestamptz not null default now(),
  updated_at  timestamptz not null default now(),
  deleted_at  timestamptz                         -- 削除（30日後に中身ごと消す）
);
create unique index vault_name_idx on vault (name) where deleted_at is null;

-- 金庫のメンバー（ユーザーかグループのどちらか一方）
create table vault_member (
  id       uuid primary key,
  vault_id uuid not null references vault(id) on delete cascade,
  user_id  uuid references app_user(id) on delete cascade,
  group_id uuid references user_group(id) on delete cascade,
  role     text not null check (role in ('read', 'write', 'admin')),
  check ((user_id is null) <> (group_id is null))
);
create unique index vault_member_user_idx on vault_member (vault_id, user_id) where user_id is not null;
create unique index vault_member_group_idx on vault_member (vault_id, group_id) where group_id is not null;
create index vault_member_by_user_idx on vault_member (user_id);
create index vault_member_by_group_idx on vault_member (group_id);

create table secret (
  id              uuid primary key,
  vault_id        uuid not null references vault(id) on delete cascade,
  path            text not null,
  description     text not null default '',
  current_version int not null,
  created_at      timestamptz not null default now(),
  updated_at      timestamptz not null default now(),
  updated_by      text,                            -- 最後に変えた人（ユーザー名か「トークン: 名前」）
  deleted_at      timestamptz                      -- 削除（30日後に版ごと消す）
);
create unique index secret_path_idx on secret (vault_id, path) where deleted_at is null;

-- 値の版. 値は金庫の鍵で暗号化する（AAD はシークレットの ID と版の番号）
create table secret_version (
  secret_id  uuid not null references secret(id) on delete cascade,
  version    int not null,
  value_enc  bytea not null,
  created_at timestamptz not null default now(),
  created_by text,
  primary key (secret_id, version)
);

-- 金庫のアクセストークン（サーバー・CI 用）. path_prefix の下だけを扱える
create table vault_token (
  id           uuid primary key,
  vault_id     uuid not null references vault(id) on delete cascade,
  name         text not null,
  prefix       text not null,                    -- 画面に出す先頭部分（stoutouwai_vt_xxxx）
  token_hash   bytea not null unique,
  path_prefix  text not null default '',
  can_write    boolean not null default false,
  created_by   uuid references app_user(id) on delete set null,
  created_at   timestamptz not null default now(),
  expires_at   timestamptz,
  last_used_at timestamptz,
  revoked_at   timestamptz
);
create index vault_token_vault_idx on vault_token (vault_id);

-- ------------------------------------------------------------------ 運用

-- 複数ノードで1つだけ動かす定期処理のリース
create table job_lock (
  name       text primary key,
  holder     text not null,
  expires_at timestamptz not null
);

create table audit_log (
  id       bigserial primary key,
  at       timestamptz not null default now(),
  actor_id uuid,
  via      text not null,
  action   text not null,
  target   text,
  detail   jsonb not null default '{}',
  vault_id uuid                                  -- 金庫の操作なら、その金庫（金庫の管理者が見る監査ログ）
);
create index audit_log_at_idx on audit_log (at desc);
create index audit_log_vault_idx on audit_log (vault_id, id desc) where vault_id is not null;

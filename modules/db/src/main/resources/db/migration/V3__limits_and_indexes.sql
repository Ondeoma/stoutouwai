-- 定期処理・無効にしたときの削除で使う索引
create index session_user_idx on session (user_id);
create index vault_deleted_idx on vault (deleted_at) where deleted_at is not null;
create index secret_deleted_idx on secret (deleted_at) where deleted_at is not null;

-- 個人（サービスアカウントでない）の APIキーの有効期限は 365 日まで. 今ある無期限・長すぎるキーは、今から 90 日で切れるようにする
update api_key k set expires_at = now() + interval '90 days'
  from app_user u
  where u.id = k.user_id and not u.service and k.revoked_at is null
    and (k.expires_at is null or k.expires_at > now() + interval '365 days');

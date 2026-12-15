-- 前の版（v0.5.28 の移し替えの前の版）が入れ替えの間に id_token の列に書いたセッションを、V5 と同じ形で
-- sso_claims・auth_time に移してから、id_token の列を消す（sbirds-lib v0.5.31）. sso_claims が入っている行はそのまま. 読めない値は捨てる
-- （auth_time が空 = 値の表示の前に再認証を求める）. 古い版は id_token の列を読むので、全台をまとめて入れ替え、古い版を先に止めてから流す
do $$
declare r record; p jsonb;
begin
  for r in select token_hash, id_token from session where id_token is not null and sso_claims is null loop
    begin
      p := convert_from(decode(rpad(translate(split_part(r.id_token, '.', 2), '-_', '+/'),
             ((length(split_part(r.id_token, '.', 2)) + 3) / 4) * 4, '='), 'base64'), 'UTF8')::jsonb;
      update session set sso_claims = jsonb_strip_nulls(jsonb_build_object(
        'iss', p->'iss', 'aud', p->'aud', 'sub', p->'sub', 'sbirds_apps', p->'sbirds_apps', 'sbirds_app', p->'sbirds_app',
        'sbirds_logos', p->'sbirds_logos', 'sbirds_app_logo', p->'sbirds_app_logo'))::text,
        auth_time = case when jsonb_typeof(p->'auth_time') = 'number' then to_timestamp((p->>'auth_time')::double precision) end
      where token_hash = r.token_hash;
    exception when others then
      null;
    end;
  end loop;
end $$;
alter table session drop column id_token;

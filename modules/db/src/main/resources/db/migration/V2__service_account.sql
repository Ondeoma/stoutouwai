-- サービスアカウント（サーバーやスクリプトが使う、ログインしない利用者）。管理の画面で作り、APIキーを発行する
alter table app_user add column service boolean not null default false;

-- これより前に DB へ直接作ったサーバー用の利用者（sub が system: で始まる）も、サービスアカウントとして扱う
update app_user set service = true where sub like 'system:%';

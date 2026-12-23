# stoutouwai

stoutouwai は、チームのシークレット（パスワード・API キー・証明書などの秘密の値）を安全に預けて、人とサーバーに必要な分だけ渡すためのツールです。ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **金庫**: シークレットは「金庫」にまとめて預けます。金庫ごとにメンバー（人か IdP のグループ）と役割（読み取り・書き込み・管理）を決めます。
  メンバーでない人には、金庫の中身・メンバーを見せません（金庫の一覧にも出しません。名前は全体で一意なので、同じ名前で作ろうとすると、その名前が使われていることは分かります）
  IdP が sruru なら、まだ一度もログインしていない人もメンバーの候補に出ます（ユーザーを探すときに sruru の利用者を先に登録します）
- **シークレット**: `prod/DB_PASSWORD` のようなパスで置き、画面ではフォルダーごとに並べます。値は表示（30 秒で隠れる）・コピー（30 秒後にクリップボードを空にする）ができ、
  ランダムな値も作れます（長さと文字の種類を選ぶ）
- **版の履歴**: 値を変えるたびに版が増え、前の版の値を見たり、その値に戻したりできます（新しい方から 100 版まで残します）。
  誤って入れた値・漏れた値は、金庫の管理者が版ごと消せます
- **アクセストークン**: サーバーや CI が、人のログインなしに値を取り出すためのトークン（`stoutouwai_vt_…`）。パスの接頭辞（例: `prod/`）で範囲を絞り、
  読み取りだけか書き込みも許すかを決めます。有効期限・最終使用日時が残ります
- **まとめて取り出す**: 金庫（か接頭辞の下）のシークレットを `.env`・systemd の `EnvironmentFile`・`export` 付きのシェル・JSON の形でまとめて取り出せます（[scripts/fetch-env.sh](scripts/fetch-env.sh)）
- **サービスアカウント**: 配置の作業やスクリプトなど、人ではないものが使う利用者。管理の画面で作り、API キーを発行します（ログインはできません）。
  複数の金庫をまとめて扱うときに使います（1 つの金庫を読むだけなら、範囲を絞れるアクセストークンを使います）
- **監査ログ**: 値を見た・取り出した・変えた・メンバーを変えた記録を、金庫ごとに残します（値そのものは残しません）
- **暗号化**: 値は金庫ごとの鍵（AES-256-GCM）で暗号化して DB に置き、金庫の鍵は親鍵（`MASTER_KEY`）で暗号化します。親鍵も金庫の鍵も入れ替えられます
- **兄弟のサービスとの連携**: ログインとアイコンは **sruru**（IdP）、観測は **skorimako**（サーバーのログ・トレース・メトリクスだけ。画面には別のオリジンのスクリプトを読み込みません）
- レスポンシブ対応、ダークモード

兄弟のシステム: [skea](https://github.com/Ondeoma/skea)（タスク管理）、[skiwi](https://github.com/Ondeoma/skiwi)（Wiki）、
[skawau](https://github.com/Ondeoma/skawau)（ファイル共有）、[skuaka](https://github.com/Ondeoma/skuaka)（カレンダー）、[skaka](https://github.com/Ondeoma/skaka)（Web 会議）、
[stui](https://github.com/Ondeoma/stui)（チャット）、[skereru](https://github.com/Ondeoma/skereru)（メール）、[smohua](https://github.com/Ondeoma/smohua)（フォーム）、
[skokako](https://github.com/Ondeoma/skokako)（QA データベース）、[skotare](https://github.com/Ondeoma/skotare)（監視・ステータスページ）、
[spiwakawaka](https://github.com/Ondeoma/spiwakawaka)（Git のホスティング）、[skakapo](https://github.com/Ondeoma/skakapo)（AI エージェント）、
[skorimako](https://github.com/Ondeoma/skorimako)（オブザーバビリティ）、[sruru](https://github.com/Ondeoma/sruru)（IdP）、
[sweka](https://github.com/Ondeoma/sweka)（プレビュー・デプロイ）。

設計の詳細は [docs/design.md](docs/design.md)。

## 構成

| モジュール | 内容 |
|---|---|
| `modules/shared` | バックエンドと画面（Scala.js）で共有する API の型と、名前の決まり（circe） |
| `modules/core` | ドメインの純粋なロジック（鍵束と暗号化・値の作成・まとめての書き出し） |
| `modules/db` | doobie のストア、Flyway のマイグレーション |
| `modules/api` | http4s のルート、認証（セッション・API キー・アクセストークン）と、金庫・シークレットのサービス（権限の確認と監査）。OIDC のログインは sbirds-lib |
| `modules/app` | 起動・設定（環境変数）・画面の配信 |
| `modules/web` | 画面（[Scalactive](https://github.com/Ondeoma/scalactive) の `.st` 単一ファイルコンポーネント） |
| `frontend/` | Vite。Scala.js の出力をビルドする。PWA の manifest・アイコン |

技術: Scala 3.9 LTS、Cats Effect 3、http4s 1.0（マイルストーン版）、doobie、Flyway、PostgreSQL 17、Scala.js + Scalactive。共通の部品は [sbirds-lib](https://github.com/Ondeoma/sbirds-lib)。

## 開発

必要なもの: JDK 25、sbt、Node.js、Docker。

```bash
docker compose -f docker-compose.dev.yml up -d --wait   # PostgreSQL (:54465。テスト用の stoutouwai_test も作る)
scripts/dev-restart.sh                                   # バックエンドを :8128 で起動（scripts/dev-env.sh の設定。DEV_LOGIN=true）
cd frontend && npm install && npm run dev                # 画面を :5207 で起動（/api と /auth は :8128 へ中継）
```

http://localhost:5207 を開き、名前を入れてログインします（開発用のログイン。本番は OIDC）。
開発用のログインでは、`MASTER_KEY` を入れなくても開発用の固定の親鍵で動きます（本番では起動しません）。

```bash
. scripts/dev-env.sh && sbt test          # テスト。TEST_DATABASE_URL がなければ DB を使うテストは飛ばす
sbt web/fastLinkJS                         # 画面（Scala.js）だけをコンパイル
(cd frontend && npm run build)             # 画面をビルド（frontend/dist）
```

テストは `modules/core`（暗号化・親鍵の入れ替え・値の作成・書き出し・名前の決まり）、`modules/db`（ストア）、
`modules/api`（ルートを通した一通りの流れ・権限・アクセストークン・親鍵の入れ替え・守りのヘッダー）にあります。

## 配布・起動

```bash
scripts/dist.sh                                     # dist/lib/*.jar と dist/static（画面）を作る
STATIC_DIR=dist/static java -cp 'dist/lib/*' stoutouwai.app.Main
```

### 環境変数

| 変数 | 内容 |
|---|---|
| `DATABASE_URL`・`DATABASE_USER`・`DATABASE_PASSWORD` | PostgreSQL（必須）。`DATABASE_POOL_SIZE`（既定 10） |
| `PUBLIC_URL` | 利用者から見た URL（必須。例: `https://stoutouwai.example.com`） |
| `MASTER_KEY` | 親鍵（必須。`openssl rand -base64 32` で作る 32 バイト。**全ノードで同じ値**。失うとシークレットは二度と読めません） |
| `MASTER_KEY_PREVIOUS` | 親鍵を入れ替えるときの前の親鍵（カンマ区切りで複数可）。起動時に金庫の鍵を今の親鍵で暗号化し直す。全部済んだら外してよい |
| `HTTP_PORT` | 待ち受けるポート（既定 8080） |
| `BIND_HOST` | 待ち受けるアドレス（既定 `0.0.0.0`。`DEV_LOGIN` のときは既定 `127.0.0.1`） |
| `STATIC_DIR` | ビルドした画面（`dist/static`）。指定すると画面も配信する |
| `OIDC_ISSUER`・`OIDC_CLIENT_ID`・`OIDC_CLIENT_SECRET` | OIDC の IdP（sruru）。リダイレクト URI は `${PUBLIC_URL}/auth/callback`。`OIDC_GROUPS_CLAIM`（既定 `groups`） |
| `ADMIN_GROUPS` | システム管理者にする IdP のグループ（カンマ区切り）。システム管理者も、メンバーでない金庫は見えない（管理の画面で、すべての金庫のメンバーを変えられる） |
| `TIMEZONE` | 新しいユーザーの既定のタイムゾーン（既定 `Asia/Tokyo`） |
| `OTEL_EXPORTER_OTLP_ENDPOINT`・`OTEL_EXPORTER_OTLP_HEADERS` | skorimako へログ・トレース・メトリクスを送る |
| `RATE_LIMIT_AUTH`・`RATE_LIMIT_PUBLIC` | IP ごとの1分あたりの回数の上限（0 なら制限しない。ノードごとに数える） |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。ここから来た要求だけ `X-Forwarded-For` を信じる |
| `LOG_FORMAT`（`text`・`json`）・`LOG_LEVEL` | 標準出力のログ |
| `NODE_ID` | ノードの名前（ログとリースに出る。省略するとホスト名から作る） |
| `REAUTH_MINUTES` | 画面で値を表示・コピーするときに求める、IdP（sruru）で本人が最後に認証してからの分（既定 15。0 なら求めない。API キー・アクセストークンには掛からない） |
| `API_KEY_IDLE_DAYS` | 個人の API キーを使える、最後に IdP からログインしてからの日数（既定 30。0 なら確かめない。サービスアカウントのキーには掛からない） |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ）。`PUBLIC_URL` が localhost のときか、sweka のプレビュー（`DEPLOY_ENV=preview`）のときだけ使える。このときは 127.0.0.1 だけで待ち受ける |

### 親鍵の入れ替え

1. 新しい親鍵を作る。複数台で動かしているときは、先に `MASTER_KEY` は今のまま、`MASTER_KEY_PREVIOUS` に**新しい**値を入れて、全ノードを起動し直す
   （全ノードが新しい親鍵で読めるようにしておく。これを飛ばすと、次の手順で 1 台ずつ起動し直している間、古い設定のノードが金庫の鍵を読めず、シークレットを返せない）。
2. `MASTER_KEY` に新しい値、`MASTER_KEY_PREVIOUS` に今までの値を入れて、全ノードを起動し直す。
3. 起動したノードのうち1つが、すべての金庫の鍵を新しい親鍵で暗号化し直す（シークレットの値そのものは暗号化し直さない）。
   入れ替えの途中に古い設定のノードが作った金庫の鍵も、1時間ごとの定期処理で暗号化し直す。
4. 全ノードを新しい設定にしてから1時間以上たち、ログに「知らない親鍵」の警告が出ていなければ、`MASTER_KEY_PREVIOUS` を外してよい。

この手順は、金庫の鍵（DEK）を新しい親鍵で包み直すだけで、DEK そのものと値の暗号文は変わりません。定期的な入れ替え・保管場所の変更にはこれで足ります。

**親鍵が漏れたとき**は、漏れた親鍵とその時点の DB の写し（バックアップなど）があれば DEK を取り出せるので、上の手順に加えて次を行います。

5. 金庫の鍵を作り直す: 管理の画面のセッションのシステム管理者が `POST /api/admin/rotate-keys`（すべての金庫）、
   または金庫の管理者が金庫の設定の「金庫の鍵を作り直す」（`POST /api/vaults/{金庫}/rotate-key`）。新しい DEK を作り、すべての版を暗号化し直す。
   これで、漏れた親鍵と古い DB の写しからは、作り直した後に書いた値を読めなくなる。
6. それでも、漏れた時点の DB の写しにあった値は読まれるおそれがあるので、大切な値は値そのもの（パスワード・API キーなど）を作り直す。
   古い値の入った前の版は、金庫の管理者が版の履歴から消せる。

## API

- **API キー**: 個人設定で発行する（`stoutouwai_…`。スコープは read・write・admin。DB にはハッシュだけを保存）。あなたの権限で使う。
  サービスアカウントの API キーは、システム管理者が管理の画面で発行する（そのサービスアカウントの役割で使う）。
- **アクセストークン**: 金庫の設定で発行する（`stoutouwai_vt_…`）。その金庫の、接頭辞の下のシークレットだけを扱える。
- どちらも `Authorization: Bearer <キー>` で送る。

| API | 内容 |
|---|---|
| `GET /api/vaults`・`POST /api/vaults` | 金庫の一覧・作成（人だけ） |
| `GET`・`PATCH`・`DELETE /api/vaults/{金庫}` | 金庫の情報・説明の変更・削除（削除は `?confirm={金庫}` が要る） |
| `GET`・`PUT /api/vaults/{金庫}/members` | メンバーの一覧・置き換え |
| `GET`・`POST /api/vaults/{金庫}/tokens`・`DELETE …/tokens/{ID}` | アクセストークンの一覧・発行（画面のセッションからだけ）・失効 |
| `GET /api/vaults/{金庫}/audit` | 金庫の監査ログ |
| `GET /api/vaults/{金庫}/deleted-secrets`・`POST …/deleted-secrets/{ID}/restore` | 消したシークレットの一覧・戻す（金庫の管理の役割。消してから 7 日の間） |
| `GET /api/deleted-vaults`・`POST /api/deleted-vaults/{ID}/restore` | 消した金庫の一覧・戻す（その金庫の管理の役割。消してから 7 日の間） |
| `GET /api/admin/vaults`・`GET`・`PUT /api/admin/vaults/{金庫}/members`・`POST /api/admin/deleted-vaults/{ID}/restore` | すべての金庫の名前と人数・メンバーを見る・変える・消した金庫を戻す（システム管理者。変えるのと戻すのは画面のセッションからだけ。値は返さない） |
| `POST /api/vaults/{金庫}/rotate-key`・`POST /api/admin/rotate-keys` | 金庫の鍵（DEK）を作り直す（画面のセッションからだけ。後者はシステム管理者で、すべての金庫） |
| `GET /api/vaults/{金庫}/secrets` | シークレットの一覧（値は含まない） |
| `GET`・`PUT`・`DELETE /api/vaults/{金庫}/secrets/{パス}` | 値の取り出し（`?version=` で前の版）・作成と変更（`value` か `generate`）・削除 |
| `GET`・`DELETE /api/vaults/{金庫}/versions/{パス}`・`POST …/restore/{パス}` | 版の履歴・前の版を消す（`?version=`。金庫の管理者。今の版は消せない）・前の版の値に戻す |
| `GET /api/vaults/{金庫}/env?prefix=prod/&format=dotenv` | まとめて取り出す（`dotenv`・`systemd`・`shell`・`json`） |
| `POST /api/admin/service-accounts`・`GET`・`POST /api/admin/users/{ID}/api-keys`・`DELETE …/api-keys/{キーの ID}` | サービスアカウントの作成・API キーの一覧・発行・失効（システム管理者。作成と発行は画面のセッションからだけ） |

```bash
STOUTOUWAI_URL=https://stoutouwai.example.com STOUTOUWAI_TOKEN=stoutouwai_vt_... scripts/fetch-env.sh infra prod/ > .env
```

`scripts/fetch-env.sh` は、トークンを平文で流さないよう、`https://` の URL だけを受け付けます（`http://` は localhost だけ）。
接続に 5 秒、全体に 20 秒の上限があります（`STOUTOUWAI_CONNECT_TIMEOUT`・`STOUTOUWAI_TIMEOUT` で変えられます）。

systemd のサービスで読むときは `FORMAT=systemd` を使います。どの値もダブルクォートで囲み、`\`・`"`・`` ` ``・`$` の前に `\` を置くので、`EnvironmentFile=` でそのままの値として読めます。

```bash
FORMAT=systemd STOUTOUWAI_URL=... STOUTOUWAI_TOKEN=... scripts/fetch-env.sh skea prod/ > /etc/skea/secrets.env
```

`.env`（`dotenv`）の値は、いつもシングルクォート `'…'` で囲み、中の `'` は `'\''` にします（`source .env`・`set -a; . .env` で読んでも、`` ` ``・`$`・改行などは解釈されず、そのままの値になります。
シェルでない dotenv の読み手によっては、`'` を含む値が崩れることがあります）。

## 安全のための決まり

- 値は金庫ごとの鍵で暗号化し、暗号文はシークレットと版に結び付けます（別のシークレット・別の版の暗号文に差し替えても復号できません）。
- 値はログ・監査ログ・エラーの文言に出しません。API の応答には `Cache-Control: no-store` を付けます。
- アクセストークンと API キーは、DB にハッシュだけを置きます。発行した直後に一度だけ見せます。
- API キー・アクセストークンは画面のセッションからだけ発行できます（漏れた API キーで、新しいキー・トークンやサービスアカウントは作れません）。
- 個人の API キーには有効期限が要ります（365 日まで。省くと 90 日）。持ち主が 30 日（`API_KEY_IDLE_DAYS`）IdP からログインしていなければ使えません。
- 画面のセッションは 12 時間です。
- 画面で値を表示・コピーする（`GET …/secrets/{パス}`・`GET …/env`）には、IdP（sruru）で本人が最後に認証してから 15 分（`REAUTH_MINUTES`）以内であることが要ります。
  過ぎていれば `STOUTOUWAI-1026`（403）を返し、画面は確かめてから sruru でログインし直させ（`prompt=login`・`max_age=0`）、元の画面に戻ります。
  認証の時刻は ID トークンの `auth_time` です（無い IdP ではログインの時刻。開発用のログインではログインの時刻）。
  API キー・アクセストークンでの読み出しには求めません（プログラムからの利用で再認証ができないため。スコープ・有効期限・失効・`API_KEY_IDLE_DAYS` で守ります）。
- セッションには IdP の ID トークンそのものを置かず、アプリの一覧とアカウントの確かめに要る項目（iss・aud・sub・アプリの名前とロゴ）だけを置きます。
  IdP からのログアウトは `client_id` で知らせます（`id_token_hint` は渡しません）。
- sruru で無効にした・アクセスを許すグループから外した・同意を取り消した・削除した人は、stoutouwai でも自動で止まります（セッションを消し、個人の API キーを断る）。sruru で戻すと自動で戻ります（キーはそのまま使える）。sruru のアプリの設定で `user_update_uri` に `https://<stoutouwai>/auth/user-events` を登録してください。取りこぼしに備え、1 日 1 回 sruru と照らし合わせます。金庫のアクセストークンは人に結び付かないので止まりません（必要なら失効させてください）。
- サービスアカウントは IdP からログインできません（IdP の利用者と sub が重なっても、ログインを断ります）。外すときは、管理の画面で「無効」にします。
- アクセストークンでは、メンバー・トークン・金庫の設定を変えられません。人の API キーで管理の操作をするには admin スコープが要ります。
- 消した金庫・シークレットは、7 日たつと版の履歴ごと消えます。それまでは、その金庫の管理の役割の人（と、管理の画面のシステム管理者）が画面から戻せます
  （シークレットは金庫の設定の「消したシークレット」、金庫は金庫の一覧の「消した金庫」）。同じ名前・パスのものが今あれば断ります（`STOUTOUWAI-2012`・`3015`）。
  戻すときは値を返さないので、再認証（`REAUTH_MINUTES`）は求めません。金庫を消したときに失効したアクセストークンは戻りません。監査ログは 2 年残します。
- 断った操作（権限のない金庫・接頭辞の外のパス・アクセストークンでの管理の操作）も、監査ログに `access.denied` で残します。
- 量の上限: 1 人が作れる金庫は 100 個、1 つの金庫のシークレットは 1000 件まで。
- IdP のグループは、ログインしたときに写します（セッションが 12 時間なので、遅くとも次のログインで反映されます）。
  退職などで外す人は、IdP で外せば、セッションは 12 時間以内に切れ、個人の API キーも 30 日以内に使えなくなります。すぐに止めるには、stoutouwai の管理の画面でも無効にしてください
  （無効にすると、セッションと API キーがすぐに使えなくなります。その人が発行したアクセストークンは残るので、必要なら金庫の設定で失効させます）。
- 状態を変える要求は、別のサイト（Origin が違う）からなら断ります。`Authorization` ヘッダーを付けた要求は、有効なキー・トークンでなければ Cookie のセッションでも通しません。
- 画面には CSP を付け、ほかのサイトへの埋め込みと、別のオリジンのスクリプトは許しません。
- 開発用のログイン（手元・プレビュー）の画面には、本物の値を入れないよう帯を出します（固定の親鍵で動くことがあるため）。

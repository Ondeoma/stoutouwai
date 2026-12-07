# stoutouwai

stoutouwai は、チームのシークレット（パスワード・API キー・証明書などの秘密の値）を安全に預けて、人とサーバーに必要な分だけ渡すためのツールです。ログインは OpenID Connect（OIDC）。ライセンス: MIT

- **金庫**: シークレットは「金庫」にまとめて預けます。金庫ごとにメンバー（人か IdP のグループ）と役割（読み取り・書き込み・管理）を決めます。
  メンバーでない人には、金庫があることも見せません
  IdP が sruru なら、まだ一度もログインしていない人もメンバーの候補に出ます（ユーザーを探すときに sruru の利用者を先に登録します）
- **シークレット**: `prod/DB_PASSWORD` のようなパスで置き、画面ではフォルダーごとに並べます。値は表示（30 秒で隠れる）・コピーができ、
  ランダムな値も作れます（長さと文字の種類を選ぶ）
- **版の履歴**: 値を変えるたびに版が増え、前の版の値を見たり、その値に戻したりできます
- **アクセストークン**: サーバーや CI が、人のログインなしに値を取り出すためのトークン（`stoutouwai_vt_…`）。パスの接頭辞（例: `prod/`）で範囲を絞り、
  読み取りだけか書き込みも許すかを決めます。有効期限・最終使用日時が残ります
- **まとめて取り出す**: 金庫（か接頭辞の下）のシークレットを `.env`・systemd の `EnvironmentFile`・`export` 付きのシェル・JSON の形でまとめて取り出せます（[scripts/fetch-env.sh](scripts/fetch-env.sh)）
- **サービスアカウント**: 配置の作業やスクリプトなど、人ではないものが使う利用者。管理の画面で作り、API キーを発行します（ログインはできません）。
  複数の金庫をまとめて扱うときに使います（1 つの金庫を読むだけなら、範囲を絞れるアクセストークンを使います）
- **監査ログ**: 値を見た・取り出した・変えた・メンバーを変えた記録を、金庫ごとに残します（値そのものは残しません）
- **暗号化**: 値は金庫ごとの鍵（AES-256-GCM）で暗号化して DB に置き、金庫の鍵は親鍵（`MASTER_KEY`）で暗号化します。親鍵は入れ替えられます
- **兄弟のサービスとの連携**: ログインとアイコンは **sruru**（IdP）、観測は **skorimako**
- レスポンシブ対応、ダークモード

兄弟のシステム: [skea](https://github.com/Ondeoma/skea)（タスク管理）、[skiwi](https://github.com/Ondeoma/skiwi)（Wiki）、
[skawau](https://github.com/Ondeoma/skawau)（ファイル共有）、[skuaka](https://github.com/Ondeoma/skuaka)（カレンダー）、[skaka](https://github.com/Ondeoma/skaka)（Web 会議）、
[stui](https://github.com/Ondeoma/stui)（チャット）、[skereru](https://github.com/Ondeoma/skereru)（メール）、[smohua](https://github.com/Ondeoma/smohua)（フォーム）、
[skorimako](https://github.com/Ondeoma/skorimako)（オブザーバビリティ）、[sruru](https://github.com/Ondeoma/sruru)（IdP）。

設計の詳細は [docs/design.md](docs/design.md)。

## 構成

| モジュール | 内容 |
|---|---|
| `modules/shared` | バックエンドと画面（Scala.js）で共有する API の型と、名前の決まり（circe） |
| `modules/core` | ドメインの純粋なロジック（鍵束と暗号化・値の作成・役割・まとめての書き出し） |
| `modules/db` | doobie のストア、Flyway のマイグレーション、ジョブのリース |
| `modules/auth` | OIDC（Authorization Code + PKCE）、API キー、アクセストークン |
| `modules/api` | http4s のルートと、金庫・シークレットのサービス（権限の確認と監査） |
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
| `ADMIN_GROUPS` | システム管理者にする IdP のグループ（カンマ区切り）。システム管理者は、どの金庫でも管理者として扱う |
| `TIMEZONE` | 新しいユーザーの既定のタイムゾーン（既定 `Asia/Tokyo`） |
| `OTEL_EXPORTER_OTLP_ENDPOINT`・`OTEL_EXPORTER_OTLP_HEADERS` | skorimako へログ・トレース・メトリクスを送る |
| `RATE_LIMIT_AUTH`・`RATE_LIMIT_PUBLIC` | IP ごとの1分あたりの回数の上限（0 なら制限しない。ノードごとに数える） |
| `TRUSTED_PROXIES` | リバースプロキシの IP か CIDR（カンマ区切り）。ここから来た要求だけ `X-Forwarded-For` を信じる |
| `LOG_FORMAT`（`text`・`json`）・`LOG_LEVEL` | 標準出力のログ |
| `NODE_ID` | ノードの名前（ログとリースに出る。省略するとホスト名から作る） |
| `DEV_LOGIN` | `true` で開発用のログイン（名前だけ）。`PUBLIC_URL` が localhost のときか、sweka のプレビュー（`DEPLOY_ENV=preview`）のときだけ使える。このときは 127.0.0.1 だけで待ち受ける |

### 親鍵の入れ替え

1. 新しい親鍵を作る。複数台で動かしているときは、先に `MASTER_KEY` は今のまま、`MASTER_KEY_PREVIOUS` に**新しい**値を入れて、全ノードを起動し直す
   （全ノードが新しい親鍵で読めるようにしておく。これを飛ばすと、次の手順で 1 台ずつ起動し直している間、古い設定のノードが金庫の鍵を読めず、シークレットを返せない）。
2. `MASTER_KEY` に新しい値、`MASTER_KEY_PREVIOUS` に今までの値を入れて、全ノードを起動し直す。
3. 起動したノードのうち1つが、すべての金庫の鍵を新しい親鍵で暗号化し直す（シークレットの値そのものは暗号化し直さない）。
   入れ替えの途中に古い設定のノードが作った金庫の鍵も、1時間ごとの定期処理で暗号化し直す。
4. 全ノードを新しい設定にしてから1時間以上たち、ログに「知らない親鍵」の警告が出ていなければ、`MASTER_KEY_PREVIOUS` を外してよい。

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
| `GET`・`POST /api/vaults/{金庫}/tokens`・`DELETE …/tokens/{ID}` | アクセストークンの一覧・発行・失効 |
| `GET /api/vaults/{金庫}/audit` | 金庫の監査ログ |
| `GET /api/vaults/{金庫}/secrets` | シークレットの一覧（値は含まない） |
| `GET`・`PUT`・`DELETE /api/vaults/{金庫}/secrets/{パス}` | 値の取り出し（`?version=` で前の版）・作成と変更（`value` か `generate`）・削除 |
| `GET /api/vaults/{金庫}/versions/{パス}`・`POST …/restore/{パス}` | 版の履歴・前の版の値に戻す |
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

`.env`（`dotenv`）の値は、`'` を含まなければ `'…'`、`'` を含めば `"…"` で囲みます（`'` と `"`・`\`・`$`・改行を同時に含む値は、シェルの書き方 `'\''` になります）。

## 安全のための決まり

- 値は金庫ごとの鍵で暗号化し、暗号文はシークレットと版に結び付けます（別のシークレット・別の版の暗号文に差し替えても復号できません）。
- 値はログ・監査ログ・エラーの文言に出しません。API の応答には `Cache-Control: no-store` を付けます。
- アクセストークンと API キーは、DB にハッシュだけを置きます。発行した直後に一度だけ見せます。
- API キーは画面のセッションからだけ発行できます（漏れた API キーで、新しいキーやサービスアカウントは作れません）。
- サービスアカウントは IdP からログインできません（IdP の利用者と sub が重なっても、ログインを断ります）。外すときは、管理の画面で「無効」にします。
- アクセストークンでは、メンバー・トークン・金庫の設定を変えられません。人の API キーで管理の操作をするには admin スコープが要ります。
- 消した金庫・シークレットは、30 日たつと版の履歴ごと消えます。監査ログは 2 年残します。
- IdP のグループは、ログインしたときに写します。退職などで外す人は、IdP で外すのに加えて、stoutouwai の管理の画面でも無効にしてください
  （無効にすると、セッションと API キーがすぐに使えなくなります。その人が発行したアクセストークンは残るので、必要なら金庫の設定で失効させます）。
- 状態を変える要求は、別のサイト（Origin が違う）からなら断ります。画面には CSP を付け、ほかのサイトへの埋め込みは許しません。

# 開発用の環境変数（source scripts/dev-env.sh）。docker-compose.dev.yml の DB を使う
export DATABASE_URL=jdbc:postgresql://localhost:54465/stoutouwai DATABASE_USER=stoutouwai DATABASE_PASSWORD=stoutouwai
export PUBLIC_URL=${PUBLIC_URL:-http://localhost:5207} HTTP_PORT=8128
export DEV_LOGIN=true
# 回数の制限（IP ごとの1分あたり）。Vite の開発サーバー経由ではすべての要求が 127.0.0.1 から来るので、開発中は緩める
export RATE_LIMIT_AUTH=${RATE_LIMIT_AUTH:-300} RATE_LIMIT_PUBLIC=${RATE_LIMIT_PUBLIC:-1000}
# テスト（sbt test）で DB を使うもの
export TEST_DATABASE_URL=jdbc:postgresql://localhost:54465/stoutouwai_test
# 親鍵（MASTER_KEY）は DEV_LOGIN のときだけ省ける（開発用の固定の鍵を使う）

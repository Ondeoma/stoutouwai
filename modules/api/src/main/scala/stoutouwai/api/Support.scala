package stoutouwai.api

import cats.effect.*
import sbirds.http.RateLimitConfig
import sbirds.shared.AppError

import scala.concurrent.duration.*

final case class ApiConfig(adminGroups: Set[String],
                           cookieSecure: Boolean,
                           publicUrl: String,
                           // シークレットを扱うので短めにする（IdP で外した人・グループの変更も、次のログインで反映される）
                           sessionTtl: FiniteDuration = 12.hours,
                           // 人の APIキーは、持ち主がこの日数の間に IdP からログインしていなければ使えない（0 なら確かめない）
                           keyIdleDays: Int = 30,
                           // 値を表示する（復号して返す）前に求める、IdP で本人が最後に認証してからの時間（画面のセッションだけ. 0 なら求めない）
                           reauthWindow: FiniteDuration = 15.minutes,
                           cookieName: String = "stoutouwai_session",
                           devLogin: Boolean = false,
                           timezone: String = "Asia/Tokyo",
                           version: String = "0.1.0",
                           rateLimit: RateLimitConfig = RateLimitConfig())

type Res[A] = IO[Either[AppError, A]]

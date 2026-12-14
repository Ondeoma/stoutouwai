package stoutouwai.app

import sbirds.http.Env.*
import sbirds.db.*
import cats.effect.*
import stoutouwai.api.*
import stoutouwai.core.Keyring
import sbirds.auth.OidcConfig
import sbirds.http.RateLimitConfig

import scala.concurrent.duration.*

/** 設定は環境変数から読む。 */
object Config {

  /** カンマ区切りの一覧（グループの名前は空白を含むことがあるので、Env.list と違って空白では区切らない）。 */
  private def commaList(name: String): List[String] =
    opt(name).toList.flatMap(_.split(',').map(_.trim).filter(_.nonEmpty))

  def load: IO[AppConfig] = IO.fromEither(
    (for {
      dbUrl <- required("DATABASE_URL")
      dbUser <- required("DATABASE_USER")
      dbPass <- required("DATABASE_PASSWORD")
      pub <- required("PUBLIC_URL")
      // 開発用のログインは名前だけでだれにでも（管理者にも）なれるので、手元（localhost）かプレビューで開くときだけ（sbirds.http.Env.devLogin）
      devLogin <- devLogin(pub)
      oidc <- (opt("OIDC_ISSUER"), opt("OIDC_CLIENT_ID"), opt("OIDC_CLIENT_SECRET")) match {
        case (Some(_), Some(_), Some(_)) if devLogin =>
          Left("DEV_LOGIN（開発用のログイン）は OIDC と同時には使えません。本番では DEV_LOGIN を外してください")
        case (Some(i), Some(c), Some(s)) =>
          Right(Some(OidcConfig(
            i,
            c,
            s,
            s"${pub.stripSuffix("/")}/auth/callback",
            opt("OIDC_GROUPS_CLAIM").getOrElse("groups")
          )))
        case (None, None, None) if devLogin => Right(None)
        case _ => Left("OIDC_ISSUER・OIDC_CLIENT_ID・OIDC_CLIENT_SECRET を設定してください（開発中は DEV_LOGIN=true で省略できます）")
      }
      // 親鍵（金庫の鍵を暗号化する）. 入れ替えるときは、前の鍵を MASTER_KEY_PREVIOUS（カンマ区切り）に残す
      master <- opt("MASTER_KEY") match {
        case Some(k) => Keyring.parseKey(k).left.map(e => s"MASTER_KEY: $e")
        case None if devLogin => Right(Keyring.DevKey)
        case None => Left("MASTER_KEY（32バイトの鍵を base64 で。例: openssl rand -base64 32）を設定してください")
      }
      previous <-
        commaList("MASTER_KEY_PREVIOUS").zipWithIndex.foldLeft[Either[String, List[Array[Byte]]]](Right(Nil)) {
          case (acc, (k, i)) =>
            acc.flatMap(l => Keyring.parseKey(k).left.map(e => s"MASTER_KEY_PREVIOUS の ${i + 1} 番目: $e").map(l :+ _))
        }
      rate <- RateLimitConfig.fromEnv()
      // 待ち受けるアドレス（既定 0.0.0.0. 開発用のログインのときは、同じ LAN からも入れないよう 127.0.0.1）.
      // 複数台の試験（docker-compose.ha.yml）では、ロードバランサーから届くよう 0.0.0.0 を明示する
      bind <- bindHost(devLogin)
      tz <- opt("TIMEZONE").getOrElse(sbirds.http.TimeZones.Default) match {
        case z if scala.util.Try(java.time.ZoneId.of(z)).isSuccess => Right(z)
        case z => Left(s"TIMEZONE が正しくありません: $z（例: Asia/Tokyo）")
      }
    } yield {
      val base = pub.stripSuffix("/")
      AppConfig(
        port = int("HTTP_PORT").getOrElse(8080),
        db = DbConfig(dbUrl, dbUser, dbPass, int("DATABASE_POOL_SIZE").getOrElse(10)),
        oidc = oidc,
        api = ApiConfig(
          adminGroups = commaList("ADMIN_GROUPS").toSet,
          cookieSecure = base.startsWith("https://"),
          publicUrl = base,
          devLogin = devLogin,
          timezone = tz,
          // ログインしなくても使える入口の、IP ごとの1分あたりの回数（0 なら制限しない）
          rateLimit = rate,
          // 人の APIキーを使える、最後の IdP からのログインからの日数（0 なら確かめない）
          keyIdleDays = int("API_KEY_IDLE_DAYS").getOrElse(30),
          // 値の表示・コピーの前に求める、IdP で本人が最後に認証してからの分（0 なら求めない）
          reauthWindow = int("REAUTH_MINUTES").filter(_ >= 0).getOrElse(15).minutes
        ),
        staticDir = opt("STATIC_DIR"),
        keyring = new Keyring(master, previous),
        nodeId = nodeId,
        bindHost = bind
      )
    }).left.map(new IllegalArgumentException(_))
  )
}

package stoutouwai.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import doobie.implicits.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import stoutouwai.api.*
import sbirds.auth.{IdpDirectory, OidcClient, OidcConfig}
import stoutouwai.core.{ErrorCode, Keyring}
import sbirds.http.{Errors, Health, Spa, UserEventRoutes, UserReconciler}
import stoutouwai.db.*
import sbirds.observe.{HttpClientTelemetry, HttpTelemetry, Metrics, Telemetry}

import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           keyring: Keyring,
                           nodeId: String,
                           bindHost: com.comcast.ip4s.Host)

object Main extends IOApp.Simple {

  // ログにトレースの ID・操作したユーザーを載せるため、IOLocal の文脈を Java のライブラリから見えるようにする
  // （IORuntime を作る前に設定する必要がある. オブジェクトの初期化は main より先に動く）
  Telemetry.prepare()

  private val version =
    Option(getClass.getPackage.getImplementationVersion).orElse(sys.env.get("APP_VERSION")).getOrElse("dev")

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[stoutouwai] database migrated ($n migration(s) applied); node ${cfg.nodeId}")
      _ <- (for {
        _ <- Telemetry.resource("stoutouwai", version, runtime)
        xa <- Database.transactor(cfg.db)
        _ <- gauges(xa)
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build.map(HttpClientTelemetry(_))
        users = new UserStore(xa)
        vaults = new VaultStore(xa)
        activity = new ActivityStore(xa)
        lock = new JobLock(xa, cfg.nodeId)
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        sess = new SessionAuth(users, vaults, cfg.api)
        svc = new VaultService(vaults, activity, cfg.keyring)
        _ <- Resource.eval(startupNotes(cfg) *> rewrap(svc, lock))
        _ <- purgeLoop(users, vaults, activity, lock, svc).background
        // IdP（sruru）で使えなくなった利用者を止める・戻す（知らせの受け口と、取りこぼしの保険の 1 日 1 回の照らし合わせ. OIDC を使うときだけ）
        idpEvents = new IdpUserEvents(users)
        _ <- UserReconciler.optional(oidc, http, lock, idpEvents)(users.idpSubs).background
        rest =
          // ロードバランサー用のヘルスチェック。DB（プライマリ）に書けない状態なら 503
          // （例外の文〈接続先のホストなど〉は外に出さず、ログにだけ残す）
          Health.routes(
            Database.isPrimary(xa),
            s"ok ${cfg.nodeId}",
            e => sbirds.observe.Log.report(ErrorCode.HealthCheckFailed, e.toString)
          ) <+>
            UserEventRoutes.optional(oidc, idpEvents) <+>
            new AuthRoutes(oidc, users, activity, sess, cfg.api).routes <+>
            new UserRoutes(users, activity, new IdpDirectory(http, cfg.oidc), sess).routes <+>
            new VaultRoutes(svc, sess).routes <+>
            new SecretRoutes(svc, sess).routes
        all <-
          Resource.eval(cfg.staticDir.traverse(spa(_, cfg.oidc.map(_.issuer), sess.appNames))).map(_.fold(rest)(rest <+>
            _))
        httpApp <- HttpTelemetry(
          Guards.recovered(Guards(rateLimited(all, cfg.api), cfg.api).orNotFound),
          List("/api", "/auth"),
          sbirds.http.RateLimit.clientIp(_, cfg.api.rateLimit.trustedProxies)
        )
        _ <- EmberServerBuilder.default[IO]
          // 開発用のログイン（名前だけで入れる）のときは、既定ではこの機械の中だけで待ち受ける（Config の BIND_HOST）
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          .withHttpApp(httpApp)
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(s"[stoutouwai] listening on :${cfg.port} (${cfg.api.publicUrl})"))
      } yield ()).useForever
    } yield ()

  /** 前の親鍵で暗号化した金庫の鍵を、今の親鍵で暗号化し直す（1ノードだけ. 失敗しても起動は続ける）. */
  private def rewrap(svc: VaultService, lock: JobLock): IO[Unit] =
    lock.exclusive("rewrap", 10.minutes)(svc.rewrapAll.flatMap {
      (done, unknown) =>
        IO.whenA(done > 0)(sbirds.observe.Log.println(s"[stoutouwai] $done 件の金庫の鍵を、今の親鍵で暗号化し直しました")) *>
          IO.whenA(unknown > 0)(sbirds.observe.Log.report(
            ErrorCode.RewrapFailed,
            s"$unknown 件の金庫の鍵が、知らない親鍵で暗号化されています（MASTER_KEY・MASTER_KEY_PREVIOUS を確かめてください）"
          ))
    }).void.handleErrorWith(e => sbirds.observe.Log.report(ErrorCode.RewrapFailed, e.toString))

  /** DB から定期的に読むメトリクス（skorimako のダッシュボード・アラート用）。 */
  private def gauges(xa: doobie.Transactor[IO]): Resource[IO, Unit] = {
    def q(sqlText: doobie.Fragment): IO[Long] = sqlText.query[Long].unique.transact(xa)
    List(
      Metrics.gauge(
        "stoutouwai.users.total",
        "有効なユーザーの数"
      )(q(sql"select count(*) from app_user where not disabled and idp_revoked_at is null")),
      Metrics.gauge(
        "stoutouwai.sessions.active",
        "有効なセッションの数"
      )(q(sql"select count(*) from session where expires_at > now()")),
      Metrics.gauge("stoutouwai.vaults.total", "金庫の数")(q(sql"select count(*) from vault where deleted_at is null")),
      Metrics.gauge(
        "stoutouwai.secrets.total",
        "シークレットの数"
      )(q(sql"select count(*) from secret where deleted_at is null")),
      Metrics.gauge(
        "stoutouwai.tokens.active",
        "有効なアクセストークンの数"
      )(
        q(sql"select count(*) from vault_token where revoked_at is null and (expires_at is null or expires_at > now())")
      ),
      Metrics.gauge(
        "stoutouwai.reads.last_24h",
        "24時間以内の値の取り出しの回数"
      )(q(
        sql"select count(*) from audit_log where action in ('secret.read', 'secret.export') and at > now() - interval '24 hours'"
      ))
    ).sequence_
  }

  private def startupNotes(cfg: AppConfig): IO[Unit] =
    IO.whenA(cfg.oidc.isEmpty)(
      sbirds.observe.Log.println("[stoutouwai] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください")
    ) *> sbirds.observe.Log.println(s"[stoutouwai] 親鍵の指紋: ${cfg.keyring.currentId}")

  /** IP ごとの回数の制限（ログインの入口など. 数え方は sbirds-lib の RateLimit.standard. ログインした人の API には掛けない）。 */
  def rateLimited(routes: HttpRoutes[IO], cfg: ApiConfig): HttpRoutes[IO] =
    sbirds.http.RateLimit.standard(routes, cfg.rateLimit, ErrorCode.TooManyRequests)()

  /** 期限切れのセッション・消した金庫とシークレット（7日後）・監査ログ（2年後）を消し、金庫の鍵を今の親鍵にそろえる（1ノードだけ）。 */
  private def purgeLoop(users: UserStore,
                        vaults: VaultStore,
                        activity: ActivityStore,
                        lock: JobLock,
                        svc: VaultService): IO[Unit] =
    Periodic.run(10.minutes, 1.hour, ErrorCode.PurgeFailed)(lock.exclusive("purge", 50.minutes)(
      IO.realTimeInstant.flatMap(users.purgeExpired) *>
        vaults.purgeDeleted(stoutouwai.shared.Rules.DeletedKeepDays).void *>
        activity.purgeAudit(730).void
    ) *>
      // 親鍵の入れ替えの途中（古い設定のノードが残っている間）に作られた金庫の鍵も、後から今の親鍵で暗号化し直す
      rewrap(svc, lock))

  /** ビルド済みの画面の配信。存在しないパスは index.html（SPA）。CSP は index.html の中身（インラインのスクリプトのハッシュ）から起動時に作る。 */
  private def spa(dir: String, idp: Option[String], names: Request[IO] => IO[Map[String, String]]): IO[HttpRoutes[IO]] =
    Spa.indexHtml(dir).map { html =>
      val csp = Guards.pageCsp(html, idp)
      Spa.routes(
        dir,
        Spa.startsWith("api", "auth"),
        notFound = Errors.respond(ErrorCode.PageNotFound),
        finish = (_, r) => r.putHeaders("Content-Security-Policy" -> csp),
        appNames = names
      )
    }
}

package stoutouwai.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.{LoginResult, OidcClient}
import sbirds.http.{Errors, OidcLoginFlow}
import stoutouwai.core.*
import stoutouwai.db.*
import stoutouwai.shared.*

/** ログイン（OIDC・開発用）・ログアウト。 */
final class AuthRoutes(oidc: Option[OidcClient],
                       users: UserStore,
                       activity: ActivityStore,
                       val sessions: SessionAuth,
                       cfg: ApiConfig)
  extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "auth" / "login" => getAuthLogin(req)
    case req @ GET -> Root / "auth" / "callback" => getAuthCallback(req)
    case req @ POST -> Root / "auth" / "logout" => postAuthLogout(req)
    case req @ POST -> Root / "auth" / "dev-login" if cfg.devLogin => postAuthDevLogin(req)
    case GET -> Root / "api" / "client-config" => getClientConfig()
  }

  private def getAuthLogin(req: Request[IO]): IO[Response[IO]] = OidcLoginFlow.login(flow)(req)

  private def getAuthCallback(req: Request[IO]): IO[Response[IO]] = OidcLoginFlow.callback(flow)(req)

  /** OIDC のログインの流れ（sbirds.http.OidcLoginFlow）に差し込む、stoutouwai の部分。 */
  private val flow = new OidcLoginFlow.Host[LoginResult] {
    val idp = oidc.map(AuthRoutes.reauthIdp)
    // state をこのブラウザの Cookie にも入れ、戻ってきたときに照合する（他人のログインを踏ませる攻撃を防ぐ）
    val cookie = OidcLoginFlow.StateCookie(
      "stoutouwai_login_state",
      cfg.cookieSecure,
      maxAge = 900
    )

    def returnTo(req: Request[IO]): String = safeReturn(param(req, "returnTo"))
    def saveState(state: String, verifier: String, nonce: String, returnTo: String): IO[Unit] =
      users.saveLoginState(state, verifier, nonce, returnTo)
    def takeState(state: String): IO[Option[(String, String, String)]] = users.takeLoginState(state)
    def redirect(to: String): IO[Response[IO]] = AuthRoutes.this.redirect(to)

    def withoutIdp(req: Request[IO], back: String): IO[Response[IO]] =
      if cfg.devLogin then AuthRoutes.this.redirect(s"/login?returnTo=${urlEncode(back)}")
      else err(ErrorCode.OidcNotConfigured)

    def failed(req: Request[IO], f: OidcLoginFlow.Failure): IO[Response[IO]] = {
      import OidcLoginFlow.Failure.*
      // 詳しい理由（IdP の応答など）は監査ログにだけ残し、画面には出さない
      def denied(e: Throwable) = activity.audit(
        None,
        "web",
        "auth.denied",
        None,
        Json.obj("error" -> String.valueOf(e.getMessage).take(500).asJson)
      ) *> err(ErrorCode.LoginFailed)
      f match {
        case NotConfigured => err(ErrorCode.OidcNotConfigured)
        case ParamsMissing => err(ErrorCode.LoginCodeStateRequired)
        case BrowserMismatch | Expired => err(ErrorCode.LoginExpired)
        case Denied(e) => denied(e)
        case Failed(e) => denied(e)
        case IdpError(e, _) => Errors.respondLogged(ErrorCode.LoginFailed, e.take(100), Some(req))
      }
    }

    def loggedIn(req: Request[IO], res: LoginResult, back: String): IO[Response[IO]] =
      for {
        // アイコンは IdP（sruru）の picture をそのまま写す（外されていれば外す）
        uo <- users.upsert(
          res.identity.sub,
          res.identity.name,
          res.identity.email,
          res.identity.picture,
          cfg.timezone
        )
        r <- uo match {
          case None => err(ErrorCode.LoginFailed) // サービスアカウントと同じ sub
          case Some(u) if u.disabled => err(ErrorCode.UserDisabled)
          case Some(u) =>
            // ID トークンそのものは持たず、要る項目（sessionClaims）と本人が認証した時刻だけを持つ.
            // auth_time が無い IdP では、ログインの時刻を使う（sruru は必ず付ける）
            users.syncGroups(u.id, res.identity.groups) *> sessions.drop(req) *>
              IO.realTimeInstant.flatMap(now =>
                AuthRoutes.this.loggedIn(u, "web", Some(res.sessionClaims), res.identity.authTime.getOrElse(now))
              ).flatMap(c => AuthRoutes.this.redirect(back, Some(c)))
        }
      } yield r
  }

  private def postAuthLogout(req: Request[IO]): IO[Response[IO]] =
    sessions.revoke(req).flatMap { c =>
      OidcLoginFlow.logoutRedirect(oidc, s"${cfg.publicUrl.stripSuffix("/")}/").flatMap { to =>
        Ok(Json.obj("redirect" -> to.asJson)).map(_.addCookie(c))
      }
    }

  private def postAuthDevLogin(req: Request[IO]): IO[Response[IO]] =
    body[Json](req) { j =>
      val c = j.hcursor
      val name = c.get[String]("name").getOrElse("").trim
      val admin = c.get[Boolean]("admin").getOrElse(false)
      if name.isEmpty then err(ErrorCode.NameRequired)
      else if name.length > 100 then err(ErrorCode.NameTooLong)
      else
        users.upsert(
          s"dev:$name",
          name,
          c.get[String]("email").toOption.filter(_.contains("@")),
          None,
          cfg.timezone
        ).flatMap(_.fold(err(ErrorCode.LoginFailed)) { u0 =>
          devLoggedIn(u0, admin, c.get[String]("returnTo").toOption)
        })
    }

  private def devLoggedIn(u0: User, admin: Boolean, returnTo: Option[String]): IO[Response[IO]] =
    for {
      _ <- users.update(u0.id, Option.when(admin)(true), None)
      u <- users.find(u0.id).map(_.getOrElse(u0))
      // 開発用のログインには IdP が無いので、ログインの時刻を本人が認証した時刻にする
      now <- IO.realTimeInstant
      ck <- loggedIn(u, "web", None, now)
      r <- Ok(Json.obj("redirect" -> safeReturn(returnTo).asJson)).map(_.addCookie(ck))
    } yield r

  private def getClientConfig(): IO[Response[IO]] =
    Ok(ClientConfigDto(cfg.devLogin && oidc.isEmpty, cfg.version))

  /** ログイン後に戻る先（同じサイトのパスだけ）。 */
  private def safeReturn(s: Option[String]): String =
    sbirds.shared.SafePath.orElse(s)

  /** ログインした: セッションを発行する。 */
  private def loggedIn(u: User, via: String, claims: Option[String], authTime: java.time.Instant): IO[ResponseCookie] =
    sessions.issue(u, claims, authTime).flatTap(_ =>
      activity.audit(Some(u.id), via, "auth.login", None, Json.obj()) *>
        sbirds.observe.Metrics.count("stoutouwai.logins", "via" -> via)
    )

}

object AuthRoutes {

  /**
   * 画面が再認証を求めるとき（`/auth/login?prompt=login`）は、IdP に `max_age=0` も付ける
   * （本人にもう一度認証させ、戻ってきた ID トークンの auth_time を新しくする）.
   */
  def reauthIdp(o: OidcClient): OidcLoginFlow.Idp[LoginResult] = {
    val base = OidcLoginFlow.Idp(o)
    new OidcLoginFlow.Idp[LoginResult] {
      def authorizationUri(state: String, verifier: String, nonce: String): IO[Uri] =
        base.authorizationUri(state, verifier, nonce)
      override def authorizationUri(state: String,
                                    verifier: String,
                                    nonce: String,
                                    extra: List[(String, String)]): IO[Uri] =
        base.authorizationUri(state, verifier, nonce, withMaxAge(extra))
      def authenticate(code: String, verifier: String, nonce: String, now: java.time.Instant): IO[LoginResult] =
        base.authenticate(code, verifier, nonce, now)
    }
  }

  /** prompt=login のときは max_age=0 を足す. */
  def withMaxAge(extra: List[(String, String)]): List[(String, String)] =
    if extra.contains("prompt" -> "login") && !extra.exists(_._1 == "max_age") then extra :+ ("max_age" -> "0")
    else extra
}

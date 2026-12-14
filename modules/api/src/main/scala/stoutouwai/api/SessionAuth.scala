package stoutouwai.api

import cats.effect.*
import org.http4s.*
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import sbirds.http.{HttpParts, SessionAuthBase, SessionCookie}
import stoutouwai.core.*
import stoutouwai.db.*

import java.time.Instant

/**
 * 認証: Cookie のセッション、`Authorization: Bearer <人のAPIキー>`、または `Bearer <金庫のアクセストークン>`（骨組みは sbirds-lib の SessionAuthBase）.
 * `Authorization` ヘッダーがあれば、それが有効な人の APIキーのときだけ通す（Cookie のセッションには落ちない.
 * CSRF の確認は Authorization の無い要求にだけ掛かるので、Authorization と Cookie の両方がある要求を Cookie で通さない）.
 */
final class SessionAuth(users: UserStore, vaults: VaultStore, cfg: ApiConfig)
  extends SessionAuthBase[AuthSession](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike,
    strictBearer = true
  ) {

  private def isAdmin(u: User, gs: List[Group]) = u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name))

  /** Authorization があれば（Bearer でなくても）キーの要求として扱い、形が違えば断る. */
  override protected def keyOf(req: Request[IO]): Option[String] =
    Option.when(req.headers.get[Authorization].isDefined)(bearer(req).getOrElse(""))

  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[AuthSession]] =
    users.findKey(hash, now, cfg.keyIdleDays).map(_.map { (u, gs, kid, scopes) =>
      AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet))
    })

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] =
    users.findSession(hash, now).map(_.map((u, gs, at) => AuthSession(u, gs, isAdmin(u, gs), authTime = at)))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** 呼び出し元: 金庫のアクセストークンか、人（セッション・人の APIキー）. */
  def caller(req: Request[IO]): IO[Option[Caller]] =
    HttpParts.bearer(req).filter(VaultTokens.looksLike) match {
      case Some(token) => vaults.findToken(Crypto.sha256(token), Instant.now()).map(_.map(Caller.Token(_)))
      case None => fromRequest(req).map(_.map(Caller.Person(_)))
    }

  /**
   * セッションを発行する. claims は LoginResult.sessionClaims（開発用のログインでは None）.
   * authTime は IdP で本人が最後に認証した時刻（今より後の値は今にそろえる）.
   */
  def issue(user: User, claims: Option[String], authTime: Instant): IO[ResponseCookie] = {
    val at = Some(authTime).filter(_.isBefore(Instant.now())).getOrElse(Instant.now())
    cookie.issue((hash, expires) => users.createSession(hash, user.id, expires, claims, Some(at)))
  }

  /** 値を表示してよいほど最近に本人が認証したか（AuthSession.recentlyAuthenticated. API キーは常に true）. */
  def recentlyAuthenticated(s: AuthSession): IO[Boolean] =
    IO.realTimeInstant.map(now => s.recentlyAuthenticated(now, java.time.Duration.ofMillis(cfg.reauthWindow.toMillis)))
}

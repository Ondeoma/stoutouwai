package stoutouwai.api

import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import sbirds.http.{HttpParts, SessionCookie}
import stoutouwai.core.*
import stoutouwai.db.*

import java.time.Instant

/** 認証: Cookie のセッション、`Authorization: Bearer <人のAPIキー>`、または `Bearer <金庫のアクセストークン>`。 */
final class SessionAuth(users: UserStore, vaults: VaultStore, cfg: ApiConfig) {

  private val cookie = new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl)

  private def isAdmin(u: User, gs: List[Group]) = u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name))

  /**
   * 人の認証. `Authorization` ヘッダーがあれば、それが有効な人の APIキーのときだけ通す（Cookie のセッションには落ちない.
   * CSRF の確認は Authorization の無い要求にだけ掛かるので、Authorization と Cookie の両方がある要求を Cookie で通さない）.
   */
  def fromRequest(req: Request[IO]): IO[Option[AuthSession]] =
    if req.headers.get[Authorization].isDefined then
      bearer(req) match {
        case Some(token) =>
          users.findKey(Crypto.sha256(token), Instant.now(), cfg.keyIdleDays).map(_.map {
            (u, gs, kid, scopes) =>
              AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet))
          })
        case None => IO.pure(None)
      }
    else
      cookie.hash(req) match {
        case None => IO.pure(None)
        case Some(hash) =>
          users.findSession(hash, Instant.now()).map(_.map((u, gs, at) =>
            AuthSession(u, gs, isAdmin(u, gs), authTime = at)
          ))
      }

  /** 呼び出し元: 金庫のアクセストークンか、人（セッション・人の APIキー）. */
  def caller(req: Request[IO]): IO[Option[Caller]] =
    HttpParts.bearer(req).filter(VaultTokens.looksLike) match {
      case Some(token) => vaults.findToken(Crypto.sha256(token), Instant.now()).map(_.map(Caller.Token(_)))
      case None => fromRequest(req).map(_.map(Caller.Person(_)))
    }

  private def bearer(req: Request[IO]): Option[String] = HttpParts.bearer(req).filter(ApiKeys.looksLike)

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

  /** sbirds のアプリの表示名（ログインしたときの ID トークンにある. API キーや開発用のログインでは空）. */
  def appNames(req: Request[IO]): IO[Map[String, String]] = cookie.appNames(req)(users.sessionClaims)

  /** 要求の Cookie のセッションを消す（ログインし直したとき. Cookie は新しいもので上書きする）. */
  def drop(req: Request[IO]): IO[Unit] = cookie.hash(req).traverse_(users.deleteSession)

  /** セッションを消す. Cookie を消す指示を返す. */
  def revoke(req: Request[IO]): IO[ResponseCookie] = cookie.revoke(req)(users.deleteSession)
}

package stoutouwai.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import stoutouwai.core.*
import sbirds.http.{Errors, RouteHelpers}
import sbirds.shared.AppError

/**
 * *Routes に共通の補助（エラー応答・認証）。本文・クエリ・パスの UUID・302 は sbirds.http.RouteHelpers。
 */
trait RouteSupport extends RouteHelpers {
  protected def sessions: SessionAuth

  protected def bodyInvalid: sbirds.shared.ErrorCode = ErrorCode.RequestBodyInvalid

  /**
   * 本文（JSON）を読む. 読めなければ RequestBodyInvalid（400）.
   * 理由には JSON の中の位置だけを出す（circe・http4s の例外の文言には本文の一部が入り、シークレットの値がログに残るため）.
   */
  override protected def body[A: io.circe.Decoder](req: Request[IO])(f: A => IO[Response[IO]]): IO[Response[IO]] =
    req.as[A].attempt.flatMap {
      case Right(b) => f(b)
      // 読み取りの途中の AppError（chunked で大きすぎる本文の BodyTooLarge など）は、そのコードで返す
      case Left(e: AppError) => fail(e)
      case Left(e) => err(ErrorCode.RequestBodyInvalid, s"リクエストの内容が正しくありません${RouteSupport.where(e)}")
    }

  /** エラーの応答（コード付きでログに出る）. detail を省くとコードの既定の文言. */
  protected def err(code: ErrorCode, detail: String | Null = null): IO[Response[IO]] =
    Errors.respond(AppError(code, Option(detail)))

  protected def fail(e: AppError): IO[Response[IO]] = Errors.respond(e)

  /** 結果が Right なら f、Left なら失敗の応答。 */
  protected def respond[A](r: Res[A])(f: A => IO[Response[IO]]): IO[Response[IO]] = r.flatMap(_.fold(fail, f))

  protected def okJson[A: io.circe.Encoder](r: Res[A]): IO[Response[IO]] = respond(r)(a => Ok(a))

  /** ログインしていなければ 401。更新系の要求を read スコープのキーで送ったら 403。 */
  protected def authed(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessions.fromRequest(req).flatMap {
      case None => err(ErrorCode.NotLoggedIn)
      case Some(s) => person(req, s)(f)
    }

  // 操作したユーザーを、トレース（スパンの属性）とこの中のログに載せる
  private def person(req: Request[IO], s: AuthSession)(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sbirds.observe.Telemetry.withUser(s.user.id.toString, s.user.name) {
      if !s.canWrite && !Guards.SafeMethods.contains(req.method) then err(ErrorCode.ApiKeyNeedsWrite)
      else f(s)
    }

  /**
   * 人（authed と同じ確認）か、金庫のアクセストークン. どちらでも使える API（シークレットの読み書き）で使う.
   * トークンの権限（金庫・パス・書き込み）は VaultService が確かめる.
   */
  protected def callerOf(req: Request[IO])(f: Caller => IO[Response[IO]]): IO[Response[IO]] =
    sessions.caller(req).flatMap {
      case None => err(ErrorCode.NotLoggedIn)
      case Some(Caller.Person(s)) => person(req, s)(s => f(Caller.Person(s)))
      case Some(c @ Caller.Token(t)) => sbirds.observe.Telemetry.withUser(s"token:${t.id}", t.name)(f(c))
    }

  /**
   * 値を表示する（復号して返す）前の確かめ: 画面のセッションは、IdP で本人が最後に認証してから ApiConfig.reauthWindow 以内であること.
   * 足りなければ ReauthRequired（403. 画面はそれを受けて IdP で再認証させる）. API キー・金庫のアクセストークンは確かめない.
   */
  protected def recentAuth(c: Caller)(f: => IO[Response[IO]]): IO[Response[IO]] = c match {
    case Caller.Person(s) =>
      sessions.recentlyAuthenticated(s).flatMap(ok => if ok then f else err(ErrorCode.ReauthRequired))
    case _: Caller.Token => f
  }

  /** システム管理者のみ（APIキーは admin スコープが必要）。 */
  protected def admin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  /** Cookie のセッションのみ（APIキーの発行など）。 */
  protected def sessionOnly(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.isSession then f(s) else err(ErrorCode.SessionOnly))

  /** 画面のセッションのシステム管理者だけ（サービスアカウントを作る・キーを発行する・全部の金庫の鍵を作り直す）. */
  protected def sessionAdmin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessionOnly(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

  protected def urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

}

object RouteSupport {

  /** 読めなかった場所（JSON のパス. 値は含まない）. */
  def where(e: Throwable): String =
    LazyList.iterate(e)(_.getCause).takeWhile(_ != null).take(5).collectFirst { case d: io.circe.DecodingFailure =>
      d.pathToRootString.fold("")(p => s"（$p）")
    }.getOrElse("")
}

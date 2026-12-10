package stoutouwai.api

import cats.data.Kleisli
import cats.effect.*
import org.http4s.*
import sbirds.http.{BodyLimit, Csrf, Errors, SecurityHeaders, Spa}
import sbirds.shared.AppError
import stoutouwai.core.ErrorCode

/**
 * すべての要求に共通の守り:
 *  - 本文の大きさの上限（2MB）。大きすぎる本文でメモリを使い切らせない。
 *  - セキュリティのヘッダー（iframe の禁止・nosniff・Referrer・https なら HSTS）。
 *  - API（/api/…）の応答は、ブラウザ・中継のキャッシュに残さない（Cache-Control: no-store. シークレットの値を返すため）。
 *  - Cookie のセッションで状態を変える要求は、別のサイト（Origin が違う）からなら断る（同じ登録ドメインの別のサービスからの CSRF も防ぐ）。
 */
object Guards {

  private val JsonLimit: Long = 2L * 1024 * 1024

  /** 状態を変えない要求のメソッド（CSRF の確認・参照専用のキーの確認で使う）。 */
  val SafeMethods: Set[Method] = Set(Method.GET, Method.HEAD, Method.OPTIONS)

  def apply(app: HttpRoutes[IO], cfg: ApiConfig): HttpRoutes[IO] = {
    val https = cfg.publicUrl.startsWith("https://")
    // Origin（なければ Referer）と Sec-Fetch-Site を確かめる. "null"（サンドボックスの iframe など）も別のサイトとして扱う
    val csrf = Csrf.Policy(cfg.publicUrl, devLocalhost = cfg.devLogin).copy(safeMethods = Csrf.SafeWithOptions)
    // すべての応答に付けるセキュリティのヘッダー（応答が自分で付けたものは残す）。iframe に入れさせない（クリックジャッキング）
    val policy = SecurityHeaders.Policy(
      hsts = SecurityHeaders.hsts(https),
      referrer = Some("same-origin"),
      csp = Some(SecurityHeaders.FrameCsp),
      keepExisting = true
    )
    val limited = BodyLimit(JsonLimit, ErrorCode.BodyTooLarge)(app)
    noStore(SecurityHeaders.routesWith(_ => policy)(
      Csrf.routes(csrf, Csrf.cookieAuth(cfg.cookieName), ErrorCode.CrossSiteRequest)(limited)
    ))
  }

  /** /api/… の応答に Cache-Control: no-store を付ける。 */
  def noStore(app: HttpRoutes[IO]): HttpRoutes[IO] = Kleisli { req =>
    val api = req.pathInfo.segments.headOption.exists(_.decoded() == "api")
    if api then app(req).map(_.putHeaders(org.http4s.headers.`Cache-Control`(CacheDirective.`no-store`)))
    else app(req)
  }

  /**
   * 処理の中で起きた例外の応答。本文が読めない・形が違う（MessageFailure）は 400、
   * それ以外は Errors.handle で 500（例外の文は返さず、コード付きでログにだけ残す）。HttpApp の一番外側に付ける。
   * MessageFailure は、パーサーの文言（本文＝シークレットの値の一部が入ることがある）をログにも出さないよう、cause を付けない
   * （どこで読めなかったかだけを RouteSupport.where で残す）。
   */
  def recovered(app: HttpApp[IO]): HttpApp[IO] = Errors.handle(
    Kleisli(req =>
      app.run(req).handleErrorWith {
        case e: MessageFailure =>
          Errors.respond(AppError(ErrorCode.RequestBodyInvalid, Some(s"リクエストの内容が正しくありません${RouteSupport.where(e)}")))
        case e => IO.raiseError(e)
      }
    ),
    ErrorCode.Unexpected
  )

  /**
   * 画面（index.html）の CSP。スクリプトは自分のサイトのものと、index.html に直接書いたもの（テーマの読み込み。ハッシュで許す）だけ。
   * 別のオリジンのスクリプト（skorimako のブラウザの観測〈RUM〉など）は許さない（このオリジンで動くスクリプトは、表示中の値を読め、
   * ログイン中の人として API を呼べるため。観測はサーバー側の OTLP だけにする）。
   * スタイルは画面の部品の scoped な style のため 'unsafe-inline'。画像はアイコン（IdP の画像は外部の https）のため広めにする。
   * ヘッダーのロゴは IdP（sruru）の別のオリジンから来るので、http の開発環境でも出るよう IdP のオリジン（idp）も足す。
   */
  def pageCsp(indexHtml: String, idp: Option[String] = None): String = {
    val idpOrigin = idp.flatMap(u => scala.util.Try(java.net.URI.create(u)).toOption)
      .filter(u => u.getScheme != null && u.getAuthority != null).map(u => s"${u.getScheme}://${u.getAuthority}")
    val inline = Spa.inlineScriptHashes(indexHtml)
    List(
      "default-src 'self'",
      ("script-src 'self'" :: inline).mkString(" "),
      "style-src 'self' 'unsafe-inline'",
      ("img-src 'self' data: blob: https:" :: idpOrigin.toList).mkString(" "),
      ("connect-src 'self'" :: sbirds.http.SecurityHeaders.ssoOrigin.toList).mkString(" "),
      "object-src 'none'",
      "base-uri 'self'",
      "form-action 'self'",
      "frame-ancestors 'none'"
    ).mkString("; ")
  }
}

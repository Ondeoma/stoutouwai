package stoutouwai.api

import sbirds.http.{RateLimit, RateLimitConfig}
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

import scala.concurrent.duration.*

/** 共通の守り（セキュリティのヘッダー・CSRF）と、IP ごとの回数の制限。DB は使わない。 */
class GuardsSpec extends CatsEffectSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = true, "https://stoutouwai.example.com")
  private val ok = HttpRoutes.of[IO] { case _ => Ok("ok") }

  private def header(r: Response[IO], k: String): Option[String] = r.headers.get(CIString(k)).map(_.head.value)

  test("ヘッダー: iframe を禁じ、API の応答はキャッシュさせない") {
    val app = Guards(ok, cfg).orNotFound
    for {
      top <- app.run(Request[IO](Method.GET, uri"/v/infra"))
      api <- app.run(Request[IO](Method.GET, uri"/api/vaults/infra/secrets/prod/KEY"))
    } yield {
      assertEquals(header(top, "X-Frame-Options"), Some("DENY"))
      assert(header(top, "Content-Security-Policy").exists(_.contains("frame-ancestors 'none'")))
      assertEquals(header(top, "Strict-Transport-Security"), Some("max-age=31536000"))
      assertEquals(header(top, "Cache-Control"), None)
      assertEquals(header(api, "Cache-Control"), Some("no-store"))
      assertEquals(header(api, "X-Frame-Options"), Some("DENY"))
    }
  }

  test("CSRF: Cookie のセッションで、別のサイトからの更新の要求は断る") {
    val app = Guards(ok, cfg).orNotFound
    def post(origin: String) =
      Request[IO](Method.POST, uri"/api/vaults").addCookie(cfg.cookieName, "x").putHeaders("Origin" -> origin)
    for {
      evil <- app.run(post("https://evil.example"))
      same <- app.run(post("https://stoutouwai.example.com"))
      nul <- app.run(post("null"))
    } yield {
      assertEquals(evil.status, Status.Forbidden)
      assertEquals(same.status, Status.Ok)
      assertEquals(nul.status, Status.Forbidden)
    }
  }

  private def from(ip: String, method: Method, path: Uri, xff: Option[String] = None): Request[IO] = {
    val r = Request[IO](method, path).withAttribute(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        SocketAddress(ipv4"10.0.0.2", port"8080"),
        SocketAddress(IpAddress.fromString(ip).get, port"50000"),
        false
      )
    )
    xff.fold(r)(v => r.putHeaders("X-Forwarded-For" -> v))
  }

  test("回数の制限: ログインの入口は IP ごとに1分あたりの上限まで、ログインした人の API には掛けない") {
    val clock = IO.pure(10.minutes)
    val app = RateLimit.standard(
      ok,
      RateLimitConfig(authPerMinute = 2, publicPerMinute = 100),
      stoutouwai.core.ErrorCode.TooManyRequests,
      clock
    )().orNotFound
    for {
      login <- List.fill(3)(app.run(from("203.0.113.7", Method.GET, uri"/auth/login"))).sequence
      other <- app.run(from("203.0.113.8", Method.GET, uri"/auth/login"))
      api <- List.fill(5)(app.run(from("203.0.113.7", Method.GET, uri"/api/vaults"))).sequence
    } yield {
      assertEquals(login.map(_.status), List(Status.Ok, Status.Ok, Status.TooManyRequests))
      assert(header(login.last, "Retry-After").isDefined)
      assertEquals(other.status, Status.Ok) // 別の IP は別に数える
      assert(api.forall(_.status == Status.Ok))
    }
  }

  test("回数の制限: X-Forwarded-For は、信じるプロキシから来たときだけ使う") {
    val proxy = RateLimit.proxy("10.0.0.0/8").toList
    val req = (ip: String, xff: String) => from(ip, Method.GET, uri"/auth/login", Some(xff))
    // プロキシ経由なら、その左の IP（本当の相手）で数える
    assertEquals(RateLimit.clientKey(req("10.1.1.1", "198.51.100.9, 10.2.2.2"), proxy), Some("198.51.100.9"))
    // 直接つないできた相手が勝手に書いた X-Forwarded-For は使わない
    assertEquals(RateLimit.clientKey(req("203.0.113.5", "198.51.100.9"), proxy), Some("203.0.113.5"))
  }

  test("画面の CSP: index.html のインラインのスクリプトはハッシュで許し、別のオリジンのスクリプトは許さない") {
    val html =
      "<html><head><script>var t = 1</script><script type=\"module\" src=\"/assets/a.js\"></script></head></html>"
    val hash = java.util.Base64.getEncoder.encodeToString(
      java.security.MessageDigest.getInstance("SHA-256").digest("var t = 1".getBytes("UTF-8"))
    )
    val page = Guards.pageCsp(html)
    assert(page.contains(s"script-src 'self' 'sha256-$hash';"), page)
    assert(page.contains("connect-src 'self'"), page)
    assert(page.contains("frame-ancestors 'none'") && !page.contains("unsafe-eval"), page)
    // ヘッダーのロゴは IdP のオリジンから（http の開発環境でも出す）
    val dev = Guards.pageCsp(html, Some("http://localhost:8080/realms/x"))
    assert(dev.contains("img-src 'self' data: blob: https: http://localhost:8080;"), dev)
  }

  test("CSRF: 画面の開発サーバー（localhost）からの要求は、DEV_LOGIN のときだけ通す") {
    def post(c: ApiConfig) = Guards(ok, c).orNotFound.run(
      Request[IO](Method.POST, uri"/api/vaults").addCookie(cfg.cookieName, "x").putHeaders("Origin" ->
        "http://localhost:5207")
    )
    val local = cfg.copy(publicUrl = "http://localhost:8128", cookieSecure = false)
    for {
      dev <- post(local.copy(devLogin = true))
      prod <- post(local)
    } yield {
      assertEquals(dev.status, Status.Ok)
      assertEquals(prod.status, Status.Forbidden)
    }
  }
}

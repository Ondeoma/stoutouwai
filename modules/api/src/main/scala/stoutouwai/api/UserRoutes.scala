package stoutouwai.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import cats.syntax.all.*
import sbirds.auth.{Crypto, IdpDirectory}
import stoutouwai.core.*
import stoutouwai.db.*
import stoutouwai.shared.*

import java.util.UUID

/** 自分の情報・APIキー、ユーザーの一覧、管理画面（ユーザー・サービスアカウント・監査ログ）。 */
final class UserRoutes(users: UserStore, activity: ActivityStore, idp: IdpDirectory, val sessions: SessionAuth)
  extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "me" => getMe(req)
    case req @ GET -> Root / "api" / "me" / "api-keys" => getMeApiKeys(req)
    case req @ POST -> Root / "api" / "me" / "api-keys" => postMeApiKeys(req)
    case req @ DELETE -> Root / "api" / "me" / "api-keys" / UuidVar(id) => deleteMeApiKey(req, id)
    case req @ GET -> Root / "api" / "users" => getUsers(req)
    case req @ GET -> Root / "api" / "admin" / "users" => getAdminUsers(req)
    case req @ PATCH -> Root / "api" / "admin" / "users" / UuidVar(id) => patchAdminUser(req, id)
    case req @ POST -> Root / "api" / "admin" / "service-accounts" => postServiceAccount(req)
    case req @ GET -> Root / "api" / "admin" / "users" / UuidVar(id) / "api-keys" => getServiceKeys(req, id)
    case req @ POST -> Root / "api" / "admin" / "users" / UuidVar(id) / "api-keys" => postServiceKey(req, id)
    case req @ DELETE -> Root / "api" / "admin" / "users" / UuidVar(id) / "api-keys" / UuidVar(kid) =>
      deleteServiceKey(req, id, kid)
    case req @ GET -> Root / "api" / "admin" / "audit" => getAdminAudit(req)
  }

  private def getMe(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => sessions.appNames(req).flatMap(n => Ok(me(s).copy(appNames = n))))

  private def getMeApiKeys(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s => users.keys(s.user.id).flatMap(Ok(_)))

  private def postMeApiKeys(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s => body[CreateApiKeyReq](req)(r => issueKey(s, s.user.id, personal = true, r, Json.obj())))

  /**
   * APIキーを発行する（本人のキーと、サービスアカウントのキーで共通）. 発行は画面のセッションからだけ（漏れたキーで新しいキーを作らせない）.
   * admin スコープはだれでも付けられる（できることは、その人の役割の範囲. 金庫の管理者が API で金庫を管理するのに要る）.
   * 個人のキー（personal）は無期限にできない（省くと 90 日. 365 日まで）. IdP で外された人のキーを残さないため.
   */
  private def issueKey(s: AuthSession, owner: UUID, personal: Boolean, r: CreateApiKeyReq, extra: Json)
    : IO[Response[IO]] = {
    val scopes = r.scopes.map(_.trim.toLowerCase).distinct
    val days =
      if personal then r.expiresInDays.filter(_ != 0).orElse(Some(UserRoutes.DefaultPersonalKeyDays))
      else r.expiresInDays
    val invalid =
      if personal then Checks.nameAndExpiry(r.name, days, Rules.MaxPersonalKeyDays, ErrorCode.PersonalKeyExpiryTooLong)
      else Checks.nameAndExpiry(r.name, days)
    invalid match {
      case Some(code) => err(code)
      case None if scopes.isEmpty || !scopes.forall(ApiScope.all.contains) => err(ErrorCode.ApiKeyScopeInvalid)
      case None =>
        val (key, prefix) = ApiKeys.generate()
        users.createKey(owner, r.name.trim, prefix, Crypto.sha256(key), scopes, Checks.expiresAt(days)).flatMap {
          info =>
            val detail = Json.obj("name" -> info.name.asJson, "scopes" -> scopes.asJson).deepMerge(extra)
            activity.audit(Some(s.user.id), "web", "api_key.create", Some(info.id.toString), detail) *>
              Created(CreatedApiKeyDto(key, info))
        }
    }
  }

  private def deleteMeApiKey(req: Request[IO], id: UUID): IO[Response[IO]] =
    sessionOnly(req)(s =>
      users.revokeKey(s.user.id, id).flatMap {
        case true => activity.audit(Some(s.user.id), "web", "api_key.revoke", Some(id.toString), Json.obj()) *>
            NoContent()
        case false => err(ErrorCode.ApiKeyNotFound)
      }
    )

  private def getUsers(req: Request[IO]): IO[Response[IO]] =
    authed(req) { _ =>
      val q = param(req, "q")
      // IdP にいて、まだ stoutouwai にログインしたことのない人も候補に出す（先に登録して、ほかのユーザーと同じに扱う）.
      // 1 文字では IdP を引かない（入力のたびに IdP を待たせない）
      q.filter(_.length >= 2).traverse_(idp.preload(_)(u => users.preRegister(u.sub, u.name, u.email))) *>
        users.list(q, includeDisabled = false, intParam(req, "limit", 50, 500)).flatMap(us =>
          Ok(us.map(u => UserBrief(u.id, u.name, u.avatarUrl, u.service)))
        )
    }

  private def getAdminUsers(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => users.list(param(req, "q"), includeDisabled = true, 2000).flatMap(Ok(_)))

  private def patchAdminUser(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s =>
      body[UpdateUserReq](req) { r =>
        if id == s.user.id && (r.isAdmin.contains(false) || r.disabled.contains(true)) then
          err(ErrorCode.UserSelfDemotion)
        else
          users.update(id, r.isAdmin, r.disabled).flatMap {
            case true => activity.audit(Some(s.user.id), s.viaString, "user.update", Some(id.toString), r.asJson) *>
                NoContent()
            case false => err(ErrorCode.UserNotFound)
          }
      }
    )

  /** サービスアカウントを見つけて渡す（人のユーザーなら、管理の画面からはキーを扱わせない）. */
  private def serviceAccount(id: UUID)(f: User => IO[Response[IO]]): IO[Response[IO]] =
    users.find(id).flatMap {
      case None => err(ErrorCode.UserNotFound)
      case Some(u) if !u.service => err(ErrorCode.ServiceAccountOnly)
      case Some(u) => f(u)
    }

  private def postServiceAccount(req: Request[IO]): IO[Response[IO]] =
    sessionAdmin(req)(s =>
      body[CreateServiceAccountReq](req) { r =>
        val name = r.name.trim
        if name.isEmpty then err(ErrorCode.NameRequired)
        else if name.length > 100 then err(ErrorCode.NameTooLong)
        else
          users.createService(name).flatMap { u =>
            activity.audit(
              Some(s.user.id),
              "web",
              "service_account.create",
              Some(u.id.toString),
              Json.obj("name" -> name.asJson)
            ) *>
              Created(UserBrief(u.id, u.name, None, bot = true))
          }
      }
    )

  private def getServiceKeys(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(_ => serviceAccount(id)(u => users.keys(u.id).flatMap(Ok(_))))

  private def postServiceKey(req: Request[IO], id: UUID): IO[Response[IO]] =
    sessionAdmin(req)(s =>
      serviceAccount(id)(u =>
        body[CreateApiKeyReq](req)(r => issueKey(s, u.id, personal = false, r, Json.obj("account" -> u.name.asJson)))
      )
    )

  private def deleteServiceKey(req: Request[IO], id: UUID, kid: UUID): IO[Response[IO]] =
    admin(req)(s =>
      serviceAccount(id)(u =>
        users.revokeKey(u.id, kid).flatMap {
          case true => activity.audit(
              Some(s.user.id),
              s.viaString,
              "api_key.revoke",
              Some(kid.toString),
              Json.obj("account" -> u.name.asJson)
            ) *>
              NoContent()
          case false => err(ErrorCode.ApiKeyNotFound)
        }
      )
    )

  private def getAdminAudit(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      activity.auditLog(
        param(req, "before").flatMap(_.toLongOption),
        param(req, "action"),
        intParam(req, "limit", 100, 500)
      ).flatMap(Ok(_))
    )

  private def me(s: AuthSession): MeDto =
    MeDto(
      s.user.id,
      s.user.name,
      s.user.email,
      s.user.avatarUrl,
      s.isAdmin,
      s.user.timezone,
      s.viaString,
      s.scopeStrings
    )

}

object UserRoutes {

  /** 個人の APIキーで、有効期限を省いたときの日数. */
  val DefaultPersonalKeyDays = 90
}

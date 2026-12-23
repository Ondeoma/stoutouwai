package stoutouwai.api

import cats.effect.*
import org.http4s.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.*
import stoutouwai.shared.*

/**
 * 金庫・メンバー・アクセストークン・金庫の監査ログ・金庫の鍵の作り直し・消した金庫を戻す（人だけ）. シークレットは SecretRoutes.
 * アクセストークンの発行と鍵の作り直しは、画面のセッションからだけ（漏れた APIキーから、失効させても残るトークンを作らせない）.
 */
final class VaultRoutes(svc: VaultService, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "vaults" => getVaults(req)
    case req @ POST -> Root / "api" / "vaults" => postVaults(req)
    case req @ GET -> Root / "api" / "vaults" / name => getVault(req, name)
    case req @ PATCH -> Root / "api" / "vaults" / name => patchVault(req, name)
    case req @ DELETE -> Root / "api" / "vaults" / name => deleteVault(req, name)
    case req @ GET -> Root / "api" / "vaults" / name / "members" => getMembers(req, name)
    case req @ PUT -> Root / "api" / "vaults" / name / "members" => putMembers(req, name)
    case req @ GET -> Root / "api" / "vaults" / name / "tokens" => getTokens(req, name)
    case req @ POST -> Root / "api" / "vaults" / name / "tokens" => postTokens(req, name)
    case req @ DELETE -> Root / "api" / "vaults" / name / "tokens" / UuidVar(id) => deleteToken(req, name, id)
    case req @ GET -> Root / "api" / "vaults" / name / "audit" => getAudit(req, name)
    case req @ POST -> Root / "api" / "vaults" / name / "rotate-key" => postRotateKey(req, name)
    case req @ POST -> Root / "api" / "admin" / "rotate-keys" => postRotateAllKeys(req)
    case req @ GET -> Root / "api" / "deleted-vaults" => getDeletedVaults(req)
    case req @ POST -> Root / "api" / "deleted-vaults" / UuidVar(id) / "restore" => postUndeleteVault(req, id)
    case req @ GET -> Root / "api" / "admin" / "vaults" => getAdminVaults(req)
    case req @ GET -> Root / "api" / "admin" / "vaults" / name / "members" => getAdminMembers(req, name)
    case req @ PUT -> Root / "api" / "admin" / "vaults" / name / "members" => putAdminMembers(req, name)
    case req @ POST -> Root / "api" / "admin" / "deleted-vaults" / UuidVar(id) / "restore" => postAdminUndelete(req, id)
  }

  private def getAdminVaults(req: Request[IO]): IO[Response[IO]] = admin(req)(s => svc.adminList(s).flatMap(Ok(_)))

  private def getAdminMembers(req: Request[IO], name: String): IO[Response[IO]] =
    admin(req)(_ => okJson(svc.adminMembers(name)))

  /** 自分を金庫に加えられる操作なので、画面のセッションからだけ（漏れた APIキーから、すべての金庫を読ませない）. */
  private def putAdminMembers(req: Request[IO], name: String): IO[Response[IO]] =
    sessionAdmin(req)(s => body[SetMembersReq](req)(r => okJson(svc.adminSetMembers(name, s, r))))

  private def postAdminUndelete(req: Request[IO], id: java.util.UUID): IO[Response[IO]] =
    sessionAdmin(req)(s => respond(svc.adminUndelete(id, s))(_ => NoContent()))

  private def getVaults(req: Request[IO]): IO[Response[IO]] = authed(req)(s => svc.list(s).flatMap(Ok(_)))

  private def postVaults(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => body[CreateVaultReq](req)(r => respond(svc.create(s, r))(Created(_))))

  private def getVault(req: Request[IO], name: String): IO[Response[IO]] = authed(req)(s => okJson(svc.info(name, s)))

  private def patchVault(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => body[UpdateVaultReq](req)(r => okJson(svc.update(name, s, r))))

  private def deleteVault(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => respond(svc.delete(name, s, param(req, "confirm")))(_ => NoContent()))

  private def getMembers(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.members(name, s)))

  private def putMembers(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => body[SetMembersReq](req)(r => okJson(svc.setMembers(name, s, r))))

  private def getTokens(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.tokens(name, s)))

  private def postTokens(req: Request[IO], name: String): IO[Response[IO]] =
    sessionOnly(req)(s => body[CreateVaultTokenReq](req)(r => respond(svc.createToken(name, s, r))(Created(_))))

  private def deleteToken(req: Request[IO], name: String, id: java.util.UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.revokeToken(name, s, id))(_ => NoContent()))

  private def getAudit(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s =>
      okJson(svc.audit(name, s, param(req, "before").flatMap(_.toLongOption), intParam(req, "limit", 100, 500)))
    )

  private def postRotateKey(req: Request[IO], name: String): IO[Response[IO]] =
    sessionOnly(req)(s => okJson(svc.rotateKey(name, s).map(_.map(n => Json.obj("versions" -> n.asJson)))))

  private def postRotateAllKeys(req: Request[IO]): IO[Response[IO]] =
    sessionAdmin(req)(s =>
      svc.rotateAllKeys(s).flatMap((done, failed) => Ok(Json.obj("vaults" -> done.asJson, "failed" -> failed.asJson)))
    )

  /** 戻せる金庫（自分が管理の役割を持つもの）. */
  private def getDeletedVaults(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => svc.deletedVaults(s).flatMap(Ok(_)))

  private def postUndeleteVault(req: Request[IO], id: java.util.UUID): IO[Response[IO]] =
    authed(req)(s => okJson(svc.undelete(id, s)))
}

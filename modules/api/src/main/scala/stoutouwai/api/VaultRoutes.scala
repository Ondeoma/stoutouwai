package stoutouwai.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import stoutouwai.shared.*

/** 金庫・メンバー・アクセストークン・金庫の監査ログ（人だけ）. シークレットは SecretRoutes. */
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
  }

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
    authed(req)(s => body[CreateVaultTokenReq](req)(r => respond(svc.createToken(name, s, r))(Created(_))))

  private def deleteToken(req: Request[IO], name: String, id: java.util.UUID): IO[Response[IO]] =
    authed(req)(s => respond(svc.revokeToken(name, s, id))(_ => NoContent()))

  private def getAudit(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s =>
      okJson(svc.audit(name, s, param(req, "before").flatMap(_.toLongOption), intParam(req, "limit", 100, 500)))
    )
}

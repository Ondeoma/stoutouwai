package stoutouwai.api

import cats.effect.*
import org.http4s.*
import stoutouwai.core.ErrorCode
import stoutouwai.shared.*

/**
 * シークレットの読み書き（人と金庫のアクセストークンの両方）.
 * パスはスラッシュを含む（/api/vaults/{金庫}/secrets/prod/APP_SECRET）ので、残りのパスをまとめて受け取る.
 */
final class SecretRoutes(svc: VaultService, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "vaults" / name / "secrets" => getSecrets(req, name)
    case req @ GET -> "api" /: "vaults" /: name /: "secrets" /: rest => getSecret(req, name, path(rest))
    case req @ PUT -> "api" /: "vaults" /: name /: "secrets" /: rest => putSecret(req, name, path(rest))
    case req @ DELETE -> "api" /: "vaults" /: name /: "secrets" /: rest => deleteSecret(req, name, path(rest))
    case req @ GET -> "api" /: "vaults" /: name /: "versions" /: rest => getVersions(req, name, path(rest))
    case req @ DELETE -> "api" /: "vaults" /: name /: "versions" /: rest => deleteVersion(req, name, path(rest))
    case req @ POST -> "api" /: "vaults" /: name /: "restore" /: rest => postRestore(req, name, path(rest))
    case req @ GET -> Root / "api" / "vaults" / name / "env" => getEnv(req, name)
    case req @ GET -> Root / "api" / "vaults" / name / "deleted-secrets" => getDeletedSecrets(req, name)
    case req @ POST -> Root / "api" / "vaults" / name / "deleted-secrets" / UuidVar(id) / "restore" =>
      postUndeleteSecret(req, name, id)
  }

  private def path(rest: Path): String = rest.segments.map(_.decoded()).mkString("/")

  private def getSecrets(req: Request[IO], name: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(svc.secrets(name, c, param(req, "prefix").getOrElse(""))))

  /** 値を返す（画面のセッションは最近の再認証が要る）. */
  private def getSecret(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    callerOf(req)(c => recentAuth(c)(okJson(svc.read(name, c, p, param(req, "version").flatMap(_.toIntOption)))))

  private def putSecret(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    callerOf(req)(c => body[PutSecretReq](req)(r => okJson(svc.put(name, c, p, r))))

  private def deleteSecret(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    callerOf(req)(c => respond(svc.remove(name, c, p))(_ => NoContent()))

  private def getVersions(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    callerOf(req)(c => okJson(svc.versions(name, c, p)))

  /** 前の版を消す（?version=N. 人の金庫の管理の役割だけ）. */
  private def deleteVersion(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    authed(req)(s =>
      param(req, "version").flatMap(_.toIntOption) match {
        case None => err(ErrorCode.VersionNotFound)
        case Some(n) => respond(svc.deleteVersion(name, s, p, n))(_ => NoContent())
      }
    )

  private def postRestore(req: Request[IO], name: String, p: String): IO[Response[IO]] =
    callerOf(req)(c => body[RestoreReq](req)(r => okJson(svc.restore(name, c, p, r.version))))

  /** 値をまとめて返す（画面のセッションは最近の再認証が要る）. */
  private def getEnv(req: Request[IO], name: String): IO[Response[IO]] =
    callerOf(req)(c =>
      recentAuth(c)(respond(svc.env(
        name,
        c,
        param(req, "prefix").getOrElse(""),
        param(req, "format").getOrElse("dotenv")
      )) {
        (fmt, text) =>
          // 本文はそのままの文字列で返す（JSON の文字列として引用しない）
          IO.pure(
            if fmt.json then sbirds.http.HttpParts.text(Status.Ok, text, MediaType.application.json, charset = None)
            else sbirds.http.HttpParts.text(Status.Ok, text)
          )
      })
    )

  /** 戻せる（消してから Rules.DeletedKeepDays 日以内の）シークレット（人の金庫の管理の役割だけ）. */
  private def getDeletedSecrets(req: Request[IO], name: String): IO[Response[IO]] =
    authed(req)(s => okJson(svc.deletedSecrets(name, s)))

  /** 消したシークレットを戻す（人の金庫の管理の役割だけ）. */
  private def postUndeleteSecret(req: Request[IO], name: String, id: java.util.UUID): IO[Response[IO]] =
    authed(req)(s => okJson(svc.undeleteSecret(name, s, id)))
}

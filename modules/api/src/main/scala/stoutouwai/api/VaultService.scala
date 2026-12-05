package stoutouwai.api

import cats.data.EitherT
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.shared.AppError
import stoutouwai.core.*
import stoutouwai.db.*
import stoutouwai.shared.*

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.UUID

/**
 * 金庫の操作: 権限の確認、値の暗号化と復号、監査ログ.
 * 呼び出し元は人（Caller.Person）か金庫のアクセストークン（Caller.Token）. 値はログ・監査ログに出さない.
 */
final class VaultService(store: VaultStore, activity: ActivityStore, keys: Keyring) {

  private type R[A] = EitherT[IO, AppError, A]

  private def fail[A](c: ErrorCode): R[A] = EitherT.leftT(AppError(c, None))
  private def lift[A](io: IO[A]): R[A] = EitherT.liftF(io)
  private def check(ok: Boolean, c: ErrorCode): R[Unit] = if ok then EitherT.rightT(()) else fail(c)

  private def audit(c: Caller, v: Vault, action: String, target: Option[String], detail: Json = Json.obj()): R[Unit] =
    lift(activity.audit(c.userId, c.via, action, target, detail.deepMerge(tokenDetail(c)), Some(v.id)))

  private def tokenDetail(c: Caller): Json = c match {
    case Caller.Token(t) => Json.obj("token" -> t.name.asJson, "tokenId" -> t.id.asJson)
    case _ => Json.obj()
  }

  // ---------------------------------------------------------------- 権限

  /**
   * 金庫を開き、呼び出し元の役割が need 以上かを確かめる. 役割が無ければ、金庫があることも知らせない（VaultNotFound）.
   * 人の APIキーで管理の操作をするには admin スコープも要る. アクセストークンは管理の操作はできない.
   */
  private def open(name: String, c: Caller, need: String): R[(Vault, String)] =
    for {
      v <- EitherT.fromOptionF(store.findVault(name), AppError(ErrorCode.VaultNotFound, None))
      role <- c match {
        case Caller.Person(s) =>
          for {
            rs <- lift(store.roles(v.id, s.user.id))
            role <-
              EitherT.fromOption[IO](Secrets.effectiveRole(rs, s.isAdmin), AppError(ErrorCode.VaultNotFound, None))
            _ <- check(VaultRole.atLeast(role, need), ErrorCode.VaultForbidden)
            _ <- check(need != VaultRole.Admin || adminScope(s), ErrorCode.VaultForbidden)
          } yield role
        case Caller.Token(t) =>
          for {
            _ <- check(t.vaultId == v.id, ErrorCode.VaultNotFound)
            _ <- check(need != VaultRole.Admin, ErrorCode.TokenNotAllowed)
            role = if t.canWrite then VaultRole.Write else VaultRole.Read
            _ <- check(VaultRole.atLeast(role, need), ErrorCode.VaultForbidden)
          } yield role
      }
    } yield (v, role)

  private def adminScope(s: AuthSession): Boolean = s.via match {
    case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Admin)
    case _ => true
  }

  /** パスの形と、アクセストークンならその接頭辞の下かを確かめる. */
  private def checkPath(c: Caller, path: String): R[Unit] =
    check(Rules.secretPath(path), ErrorCode.SecretPathInvalid) *>
      (c match {
        case Caller.Token(t) => check(t.allows(path), ErrorCode.TokenPathDenied)
        case _ => EitherT.rightT(())
      })

  private def dek(v: Vault): R[Array[Byte]] =
    EitherT.fromOption[IO](keys.unwrap(v.id, v.kekId, v.dekEnc), AppError(ErrorCode.SecretDecryptFailed, None))

  private def secret(v: Vault, path: String): R[(UUID, Int, String)] =
    EitherT.fromOptionF(store.findSecret(v.id, path), AppError(ErrorCode.SecretNotFound, None))

  /**
   * 1 つのシークレットの情報（値は含まない）. written は今書いた版（同時にほかの書き込みがあっても、応答は自分の書いた版にする）.
   */
  private def secretDto(v: Vault, path: String, written: Option[Int] = None): R[SecretDto] =
    EitherT.fromOptionF(store.secrets(v.id, path).map(_.find(_.path == path)), AppError(ErrorCode.SecretNotFound, None))
      .map(d => written.fold(d)(w => d.copy(version = w)))

  /** 値を復号する. */
  private def decrypt(k: Array[Byte], id: UUID, ver: Int, enc: Array[Byte]): R[String] =
    EitherT.fromOption[IO](Keyring.openValue(k, id, ver, enc), AppError(ErrorCode.SecretDecryptFailed, None))

  // ---------------------------------------------------------------- 金庫

  /** 自分が使える金庫の一覧（システム管理者はすべて）. */
  def list(s: AuthSession): IO[List[VaultDto]] =
    store.listWithRoles(s.user.id, s.isAdmin).map(_.flatMap((d, rs) =>
      Secrets.effectiveRole(rs, s.isAdmin).map(r => d.copy(role = r))
    ))

  def create(s: AuthSession, r: CreateVaultReq): Res[VaultDto] = (for {
    name <- EitherT.rightT[IO, AppError](r.name.trim)
    desc = r.description.getOrElse("").trim
    _ <- check(Rules.vaultName(name), ErrorCode.VaultNameInvalid)
    _ <- check(desc.length <= Rules.MaxDescription, ErrorCode.DescriptionTooLong)
    id = UUID.randomUUID()
    v = Vault(id, name, desc, keys.newDek(id), keys.currentId)
    ok <- lift(store.createVault(v, s.user.id))
    _ <- check(ok, ErrorCode.VaultNameTaken)
    _ <- audit(Caller.Person(s), v, "vault.create", Some(name))
    d <- get(name, Caller.Person(s))
  } yield d).value

  def get(name: String, c: Caller): R[VaultDto] = for {
    (v, role) <- open(name, c, VaultRole.Read)
    n <- lift(store.secretCount(v.id))
    (ca, ua) <- lift(store.times(v.id))
  } yield VaultDto(v.id, v.name, v.description, role, n, ca, ua)

  def info(name: String, s: AuthSession): Res[VaultDto] = get(name, Caller.Person(s)).value

  def update(name: String, s: AuthSession, r: UpdateVaultReq): Res[VaultDto] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    d = r.description.trim
    _ <- check(d.length <= Rules.MaxDescription, ErrorCode.DescriptionTooLong)
    _ <- lift(store.updateDescription(v.id, d))
    _ <- audit(Caller.Person(s), v, "vault.update", Some(name))
    dto <- get(name, Caller.Person(s))
  } yield dto).value

  def delete(name: String, s: AuthSession, confirm: Option[String]): Res[Unit] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    _ <- check(confirm.contains(name), ErrorCode.VaultDeleteConfirm)
    _ <- lift(store.deleteVault(v.id))
    _ <- audit(Caller.Person(s), v, "vault.delete", Some(name))
  } yield ()).value

  // ---------------------------------------------------------------- メンバー

  def members(name: String, s: AuthSession): Res[List[MemberDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Read)
    ms <- lift(store.members(v.id))
  } yield ms).value

  def setMembers(name: String, s: AuthSession, r: SetMembersReq): Res[List[MemberDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    ms = r.members.map(m => (m.userId, m.group.map(_.trim).filter(_.nonEmpty), m.role))
    _ <- check(ms.size <= 200, ErrorCode.MemberTooMany)
    _ <- check(
      ms.forall((u, g, role) => u.isDefined != g.isDefined && VaultRole.all.contains(role)),
      ErrorCode.MemberInvalid
    )
    _ <- check(ms.exists((u, _, role) => u.isDefined && role == VaultRole.Admin), ErrorCode.MemberNeedsAdmin)
    ok <- lift(store.setMembers(v.id, ms))
    _ <- check(ok, ErrorCode.MemberUserNotFound)
    _ <- audit(
      Caller.Person(s),
      v,
      "vault.members",
      Some(name),
      Json.obj("members" -> r.members.asJson)
    )
    after <- lift(store.members(v.id))
  } yield after).value

  // ---------------------------------------------------------------- シークレット

  /** 一覧（値は含まない）. アクセストークンなら、その接頭辞の下だけ. */
  def secrets(name: String, c: Caller, prefix: String): Res[List[SecretDto]] = (for {
    _ <- check(Rules.pathPrefix(prefix), ErrorCode.PrefixInvalid)
    (v, _) <- open(name, c, VaultRole.Read)
    all <- lift(store.secrets(v.id, prefix))
  } yield c match {
    case Caller.Token(t) => all.filter(x => t.allows(x.path))
    case _ => all
  }).value

  /** 値を取り出す（version を省くと今の版）. */
  def read(name: String, c: Caller, path: String, version: Option[Int]): Res[SecretValueDto] = (for {
    _ <- checkPath(c, path)
    (v, _) <- open(name, c, VaultRole.Read)
    (id, cur, _) <- secret(v, path)
    ver = version.getOrElse(cur)
    enc <- EitherT.fromOptionF(store.versionValue(id, ver), AppError(ErrorCode.VersionNotFound, None))
    k <- dek(v)
    value <- decrypt(k, id, ver, enc)
    _ <- audit(c, v, "secret.read", Some(path), Json.obj("version" -> ver.asJson))
  } yield SecretValueDto(path, ver, value)).value

  /** 作る・値を変える（新しい版）. 値の指定が無ければ説明だけを変える. */
  def put(name: String, c: Caller, path: String, r: PutSecretReq): Res[SecretDto] = (for {
    _ <- checkPath(c, path)
    (v, _) <- open(name, c, VaultRole.Write)
    _ <- check(!(r.value.isDefined && r.generate.isDefined), ErrorCode.SecretValueBoth)
    desc = r.description.map(_.trim)
    _ <- check(desc.forall(_.length <= Rules.MaxDescription), ErrorCode.DescriptionTooLong)
    value <- r.generate match {
      case Some(g) =>
        EitherT.fromOption[IO](Secrets.generate(g).map(Some(_)), AppError(ErrorCode.GenerateInvalid, None))
      case None => EitherT.rightT[IO, AppError](r.value)
    }
    _ <- check(value.forall(_.getBytes(UTF_8).length <= Rules.MaxValueBytes), ErrorCode.SecretValueTooLarge)
    written <- value match {
      case Some(x) =>
        for {
          k <- dek(v)
          (ver, created) <-
            lift(store.writeVersion(v.id, path, desc, c.label, (id, n) => Keyring.sealValue(k, id, n, x)))
          _ <- audit(
            c,
            v,
            if created then "secret.create" else "secret.update",
            Some(path),
            Json.obj("version" -> ver.asJson, "generated" -> r.generate.isDefined.asJson)
          )
        } yield Some(ver)
      case None =>
        for {
          (id, _, _) <- EitherT.fromOptionF(
            store.findSecret(v.id, path),
            AppError(ErrorCode.SecretValueRequired, None)
          )
          _ <- desc.traverse_(d => lift(store.updateSecretDescription(id, d, c.label)))
          _ <- audit(c, v, "secret.describe", Some(path))
        } yield None
    }
    dto <- secretDto(v, path, written)
  } yield dto).value

  def remove(name: String, c: Caller, path: String): Res[Unit] = (for {
    _ <- checkPath(c, path)
    (v, _) <- open(name, c, VaultRole.Write)
    (id, _, _) <- secret(v, path)
    _ <- lift(store.deleteSecret(id))
    _ <- audit(c, v, "secret.delete", Some(path))
  } yield ()).value

  def versions(name: String, c: Caller, path: String): Res[List[VersionDto]] = (for {
    _ <- checkPath(c, path)
    (v, _) <- open(name, c, VaultRole.Read)
    (id, _, _) <- secret(v, path)
    vs <- lift(store.versions(id))
  } yield vs).value

  /** 前の版の値で、新しい版を作る. */
  def restore(name: String, c: Caller, path: String, version: Int): Res[SecretDto] = (for {
    _ <- checkPath(c, path)
    (v, _) <- open(name, c, VaultRole.Write)
    (id, _, _) <- secret(v, path)
    enc <- EitherT.fromOptionF(store.versionValue(id, version), AppError(ErrorCode.VersionNotFound, None))
    k <- dek(v)
    value <- decrypt(k, id, version, enc)
    (ver, _) <- lift(store.writeVersion(v.id, path, None, c.label, (sid, n) => Keyring.sealValue(k, sid, n, value)))
    _ <- audit(c, v, "secret.restore", Some(path), Json.obj("from" -> version.asJson, "version" -> ver.asJson))
    dto <- secretDto(v, path, Some(ver))
  } yield dto).value

  /** 接頭辞の下をまとめて取り出す. 戻り値は (Content-Type, 本文). */
  def env(name: String, c: Caller, prefix: String, format: String): Res[(String, String)] = (for {
    _ <- check(Rules.pathPrefix(prefix), ErrorCode.PrefixInvalid)
    _ <- check(List("dotenv", "systemd", "shell", "json").contains(format), ErrorCode.EnvFormatInvalid)
    _ <- c match {
      case Caller.Token(t) => check(prefix.startsWith(t.pathPrefix), ErrorCode.TokenPathDenied)
      case _ => EitherT.rightT[IO, AppError](())
    }
    (v, _) <- open(name, c, VaultRole.Read)
    rows <- lift(store.currentValues(v.id, prefix))
    k <- dek(v)
    plain <- rows.traverse((p, id, ver, enc) => decrypt(k, id, ver, enc).map(p -> _))
    entries <- EitherT.fromEither[IO](Secrets.envEntries(prefix, plain).left.map(AppError(_, None)))
    _ <- audit(c, v, "secret.export", Some(prefix), Json.obj("count" -> entries.size.asJson, "format" -> format.asJson))
  } yield format match {
    case "json" => "application/json" -> Json.obj(entries.map((k, x) => k -> x.asJson)*).noSpaces
    case "shell" => "text/plain; charset=utf-8" -> Secrets.shell(entries)
    case "systemd" => "text/plain; charset=utf-8" -> Secrets.systemd(entries)
    case _ => "text/plain; charset=utf-8" -> Secrets.dotenv(entries)
  }).value

  // ---------------------------------------------------------------- アクセストークン

  def tokens(name: String, s: AuthSession): Res[List[VaultTokenDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    ts <- lift(store.tokens(v.id))
  } yield ts).value

  def createToken(name: String, s: AuthSession, r: CreateVaultTokenReq): Res[CreatedVaultTokenDto] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    tname = r.name.trim
    prefix = r.pathPrefix.getOrElse("").trim
    _ <- check(tname.nonEmpty, ErrorCode.NameRequired)
    _ <- check(tname.length <= 100, ErrorCode.NameTooLong)
    _ <- check(Rules.pathPrefix(prefix), ErrorCode.PrefixInvalid)
    _ <- check(r.expiresInDays.forall(d => d >= 0 && d <= 3650), ErrorCode.ApiKeyExpiryTooLong)
    n <- lift(store.tokenCount(v.id))
    _ <- check(n < 100, ErrorCode.TokenTooMany)
    (token, shown) = stoutouwai.auth.VaultTokens.generate()
    exp = r.expiresInDays.filter(_ > 0).map(d => Instant.now().plusSeconds(d.toLong * 86400))
    info <- lift(store.createToken(
      v.id,
      tname,
      shown,
      sbirds.auth.Crypto.sha256(token),
      prefix,
      r.canWrite,
      s.user.id,
      exp
    ))
    _ <- audit(
      Caller.Person(s),
      v,
      "token.create",
      Some(info.id.toString),
      Json.obj("name" -> tname.asJson, "pathPrefix" -> prefix.asJson, "canWrite" -> r.canWrite.asJson)
    )
  } yield CreatedVaultTokenDto(token, info)).value

  def revokeToken(name: String, s: AuthSession, id: UUID): Res[Unit] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    t <- EitherT.fromOptionF(store.tokens(v.id).map(_.find(_.id == id)), AppError(ErrorCode.TokenNotFound, None))
    ok <- lift(store.revokeToken(v.id, id))
    _ <- check(ok, ErrorCode.TokenNotFound)
    _ <- audit(Caller.Person(s), v, "token.revoke", Some(id.toString), Json.obj("name" -> t.name.asJson))
  } yield ()).value

  def audit(name: String, s: AuthSession, before: Option[Long], limit: Int): Res[List[AuditDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    log <- lift(activity.auditLog(before, None, limit, Some(v.id)))
  } yield log).value

  // ---------------------------------------------------------------- 親鍵の入れ替え

  /** 前の親鍵で暗号化した金庫の鍵を、今の親鍵で暗号化し直す. 知らない親鍵のものは数えて返す（設定の漏れに気づけるように）. */
  def rewrapAll: IO[(Int, Int)] =
    store.allDeks.flatMap(_.foldLeftM((0, 0)) {
      case ((done, unknown), (id, kekId, enc)) =>
        if kekId == keys.currentId then IO.pure((done, unknown))
        else if !keys.knows(kekId) then IO.pure((done, unknown + 1))
        else
          keys.rewrap(id, kekId, enc) match {
            case Some(e) =>
              store.replaceDek(id, kekId, e, keys.currentId).map(ok => (done + (if ok then 1 else 0), unknown))
            case None => IO.pure((done, unknown + 1))
          }
    })
}

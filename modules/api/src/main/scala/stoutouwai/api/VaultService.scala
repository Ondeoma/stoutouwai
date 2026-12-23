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
  private def fromEither[A](e: Either[ErrorCode, A]): R[A] = EitherT.fromEither[IO](e.left.map(AppError(_, None)))

  /** ストアが AppError（上限・復号できない など）で失敗したら、その応答にする. */
  private def attempt[A](io: IO[A]): R[A] = EitherT(io.attempt.flatMap {
    case Left(e: AppError) => IO.pure(Left(e))
    case Left(e) => IO.raiseError(e)
    case Right(a) => IO.pure(Right(a))
  })

  private def audit(c: Caller, v: Vault, action: String, target: Option[String], detail: Json = Json.obj()): R[Unit] =
    lift(activity.audit(c.userId, c.via, action, target, detail.deepMerge(tokenDetail(c)), Some(v.id)))

  private def tokenDetail(c: Caller): Json = c match {
    case Caller.Token(t) => Json.obj("token" -> t.name.asJson, "tokenId" -> t.id.asJson)
    case _ => Json.obj()
  }

  // ---------------------------------------------------------------- 権限

  /**
   * 金庫を開き、呼び出し元の役割が need 以上かを確かめる. 役割が無ければ、金庫があることも知らせない（VaultNotFound）.
   * 人の APIキーで管理の操作をするには admin スコープも要る. アクセストークンは管理の操作はできず、within（パスか接頭辞）が
   * トークンの接頭辞の下でなければ断る.
   * 断ったときは監査ログ（access.denied）に残す（金庫の管理者が、探りを入れられたことに気づけるように）.
   */
  private def open(name: String, c: Caller, need: String, within: Option[String] = None): R[(Vault, String)] =
    lift(store.findVault(name)).flatMap {
      case None => denied(c, None, name, need, ErrorCode.VaultNotFound)
      case Some(v) =>
        val roles = c match {
          case Caller.Person(s) => store.roles(v.id, s.user.id)
          case Caller.Token(_) => IO.pure(Nil)
        }
        lift(roles).flatMap(rs =>
          VaultService.decide(c, v.id, rs, need, within) match {
            case Right(role) => EitherT.rightT((v, role))
            case Left(code) => denied(c, Some(v), name, need, code, within)
          }
        )
    }

  private def denied[A](c: Caller,
                        v: Option[Vault],
                        name: String,
                        need: String,
                        code: ErrorCode,
                        within: Option[String] = None): R[A] = {
    val detail = Json.obj("vault" -> name.asJson, "need" -> need.asJson, "code" -> code.code.asJson)
      .deepMerge(within.fold(Json.obj())(p => Json.obj("path" -> p.asJson))).deepMerge(tokenDetail(c))
    lift(activity.audit(c.userId, c.via, "access.denied", within.orElse(Some(name)), detail, v.map(_.id))) *> fail(code)
  }

  /** パスの形を確かめる（トークンの接頭辞は open で確かめる）. */
  private def checkPath(path: String): R[Unit] = check(Rules.secretPath(path), ErrorCode.SecretPathInvalid)

  private def dek(v: Vault, k: VaultKey): R[Array[Byte]] =
    EitherT.fromOption[IO](keys.unwrap(v.id, k), AppError(ErrorCode.SecretDecryptFailed, None))

  private def secret(v: Vault, path: String): R[(UUID, Int, String)] =
    EitherT.fromOptionF(store.findSecret(v.id, path), AppError(ErrorCode.SecretNotFound, None))

  /**
   * 1 つのシークレットの情報（値は含まない）. written は今書いた版（同時にほかの書き込みがあっても、応答は自分の書いた版にする）.
   */
  private def secretDto(v: Vault, path: String, written: Option[Int] = None): R[SecretDto] =
    EitherT.fromOptionF(store.secret(v.id, path), AppError(ErrorCode.SecretNotFound, None))
      .map(d => written.fold(d)(w => d.copy(version = w)))

  /** 値を復号する. */
  private def decrypt(k: Array[Byte], id: UUID, ver: Int, enc: Array[Byte]): R[String] =
    EitherT.fromOption[IO](Keyring.openValue(k, id, ver, enc), AppError(ErrorCode.SecretDecryptFailed, None))

  /** 書き込みの暗号化（金庫の行をロックして読んだ鍵で暗号化する）. */
  private def sealWith(v: Vault, value: String)(k: VaultKey, id: UUID, ver: Int): Option[Array[Byte]] =
    keys.unwrap(v.id, k).map(Keyring.sealValue(_, id, ver, value))

  // ---------------------------------------------------------------- 金庫

  /** 自分が使える金庫の一覧. */
  def list(s: AuthSession): IO[List[VaultDto]] =
    store.listWithRoles(s.user.id).map(_.flatMap((d, rs) =>
      VaultRole.effective(rs).map(r => d.copy(role = r))
    ))

  def create(s: AuthSession, r: CreateVaultReq): Res[VaultDto] = (for {
    name <- EitherT.rightT[IO, AppError](r.name.trim)
    desc = r.description.getOrElse("").trim
    _ <- check(Rules.vaultName(name), ErrorCode.VaultNameInvalid)
    _ <- check(desc.length <= Rules.MaxDescription, ErrorCode.DescriptionTooLong)
    id = UUID.randomUUID()
    v = Vault(id, name, desc, keys.newDek(id), keys.currentId)
    _ <- EitherT(store.createVault(v, s.user.id)).leftMap(AppError(_, None))
    _ <- audit(Caller.Person(s), v, "vault.create", Some(name))
    d <- dto(v, VaultRole.Admin)
  } yield d).value

  private def dto(v: Vault, role: String): R[VaultDto] =
    lift(store.summary(v.id)).map((n, ca, ua) => VaultDto(v.id, v.name, v.description, role, n, ca, ua))

  def get(name: String, c: Caller): R[VaultDto] = open(name, c, VaultRole.Read).flatMap(dto)

  def info(name: String, s: AuthSession): Res[VaultDto] = get(name, Caller.Person(s)).value

  def update(name: String, s: AuthSession, r: UpdateVaultReq): Res[VaultDto] = (for {
    (v, role) <- open(name, Caller.Person(s), VaultRole.Admin)
    d = r.description.trim
    _ <- check(d.length <= Rules.MaxDescription, ErrorCode.DescriptionTooLong)
    _ <- lift(store.updateDescription(v.id, d))
    _ <- audit(Caller.Person(s), v, "vault.update", Some(name))
    dto <- dto(v.copy(description = d), role)
  } yield dto).value

  def delete(name: String, s: AuthSession, confirm: Option[String]): Res[Unit] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    _ <- check(confirm.contains(name), ErrorCode.VaultDeleteConfirm)
    _ <- lift(store.deleteVault(v.id))
    _ <- audit(Caller.Person(s), v, "vault.delete", Some(name))
  } yield ()).value

  /** 戻せる（消してから Rules.DeletedKeepDays 日以内の）金庫のうち、自分が管理の役割を持つもの. */
  def deletedVaults(s: AuthSession): IO[List[DeletedVaultDto]] =
    store.deletedVaults(s.user.id).map(_.collect {
      case (d, rs) if VaultService.decide(Caller.Person(s), d.id, rs, VaultRole.Admin, None).isRight => d
    })

  /**
   * 消した金庫を戻す（消すときと同じく、その金庫の管理の役割の人. システム管理者は管理画面から: adminUndelete）. 値は返さないので再認証は求めない.
   * 失効させたアクセストークンは戻さない.
   */
  def undelete(id: UUID, s: AuthSession): Res[VaultDto] = {
    val c = Caller.Person(s)
    (for {
      v <- EitherT.fromOptionF(store.findDeletedVault(id), AppError(ErrorCode.VaultNotFound, None))
      rs <- lift(store.roles(v.id, s.user.id))
      role <- VaultService.decide(c, v.id, rs, VaultRole.Admin, None) match {
        case Right(r) => EitherT.rightT[IO, AppError](r)
        case Left(code) => denied[String](c, Some(v), v.name, VaultRole.Admin, code)
      }
      _ <- undeleted(c, v)
      d <- dto(v, role)
    } yield d).value
  }

  // ---------------------------------------------------------------- メンバー

  def members(name: String, s: AuthSession): Res[List[MemberDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Read)
    ms <- lift(store.members(v.id))
  } yield ms).value

  def setMembers(name: String, s: AuthSession, r: SetMembersReq): Res[List[MemberDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    after <- replaceMembers(s, v, r, "vault.members")
  } yield after).value

  private def replaceMembers(s: AuthSession, v: Vault, r: SetMembersReq, action: String): R[List[MemberDto]] = {
    val ms = r.members.map(m => (m.userId, m.group.map(_.trim).filter(_.nonEmpty), m.role))
    for {
      _ <- check(ms.size <= 200, ErrorCode.MemberTooMany)
      _ <- check(
        ms.forall((u, g, role) => u.isDefined != g.isDefined && VaultRole.all.contains(role)),
        ErrorCode.MemberInvalid
      )
      _ <- check(ms.exists((u, _, role) => u.isDefined && role == VaultRole.Admin), ErrorCode.MemberNeedsAdmin)
      ok <- lift(store.setMembers(v.id, ms))
      _ <- check(ok, ErrorCode.MemberUserNotFound)
      _ <- audit(Caller.Person(s), v, action, Some(v.name), Json.obj("members" -> r.members.asJson))
      after <- lift(store.members(v.id))
    } yield after
  }

  // ---------------------------------------------------------------- 管理画面（システム管理者. メンバーでない金庫も. 値は扱わない）

  def adminList(s: AuthSession): IO[List[AdminVaultDto]] = store.adminList(s.user.id)

  def adminMembers(name: String): Res[List[MemberDto]] = adminFind(name).semiflatMap(v => store.members(v.id)).value

  /** メンバーを変える. 金庫の監査ログに admin.vault.members で残る（金庫の管理の人が気づけるように）. */
  def adminSetMembers(name: String, s: AuthSession, r: SetMembersReq): Res[List[MemberDto]] =
    adminFind(name).flatMap(replaceMembers(s, _, r, "admin.vault.members")).value

  def adminUndelete(id: UUID, s: AuthSession): Res[Unit] =
    EitherT.fromOptionF(store.findDeletedVault(id), AppError(ErrorCode.VaultNotFound, None))
      .flatMap(undeleted(Caller.Person(s), _)).value

  private def adminFind(name: String): R[Vault] =
    EitherT.fromOptionF(store.findVault(name), AppError(ErrorCode.VaultNotFound, None))

  private def undeleted(c: Caller, v: Vault): R[Unit] =
    EitherT(store.undeleteVault(v.id)).leftMap(AppError(_, None)) *> audit(c, v, "vault.undelete", Some(v.name))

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
    _ <- checkPath(path)
    (v, _) <- open(name, c, VaultRole.Read, Some(path))
    (id, cur, _) <- secret(v, path)
    ver = version.getOrElse(cur)
    (key, enc) <- EitherT.fromOptionF(store.versionValue(v.id, id, ver), AppError(ErrorCode.VersionNotFound, None))
    k <- dek(v, key)
    value <- decrypt(k, id, ver, enc)
    _ <- audit(c, v, "secret.read", Some(path), Json.obj("version" -> ver.asJson))
  } yield SecretValueDto(path, ver, value)).value

  /** 作る・値を変える（新しい版）. 値の指定が無ければ説明だけを変える. */
  def put(name: String, c: Caller, path: String, r: PutSecretReq): Res[SecretDto] = (for {
    _ <- checkPath(path)
    (v, _) <- open(name, c, VaultRole.Write, Some(path))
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
          (ver, created) <- attempt(store.writeVersion(v.id, path, desc, c.label, sealWith(v, x)))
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
    _ <- checkPath(path)
    (v, _) <- open(name, c, VaultRole.Write, Some(path))
    (id, _, _) <- secret(v, path)
    _ <- lift(store.deleteSecret(id))
    _ <- audit(c, v, "secret.delete", Some(path))
  } yield ()).value

  def versions(name: String, c: Caller, path: String): Res[List[VersionDto]] = (for {
    _ <- checkPath(path)
    (v, _) <- open(name, c, VaultRole.Read, Some(path))
    (id, _, _) <- secret(v, path)
    vs <- lift(store.versions(id))
  } yield vs).value

  /** 前の版の値で、新しい版を作る. */
  def restore(name: String, c: Caller, path: String, version: Int): Res[SecretDto] = (for {
    _ <- checkPath(path)
    (v, _) <- open(name, c, VaultRole.Write, Some(path))
    (id, _, _) <- secret(v, path)
    (key, enc) <- EitherT.fromOptionF(store.versionValue(v.id, id, version), AppError(ErrorCode.VersionNotFound, None))
    k <- dek(v, key)
    value <- decrypt(k, id, version, enc)
    (ver, _) <- attempt(store.writeVersion(v.id, path, None, c.label, sealWith(v, value)))
    _ <- audit(c, v, "secret.restore", Some(path), Json.obj("from" -> version.asJson, "version" -> ver.asJson))
    dto <- secretDto(v, path, Some(ver))
  } yield dto).value

  /** 戻せる（消してから Rules.DeletedKeepDays 日以内の）シークレット（金庫の管理の役割の人だけ. 値は含まない）. */
  def deletedSecrets(name: String, s: AuthSession): Res[List[DeletedSecretDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    xs <- lift(store.deletedSecrets(v.id))
  } yield xs).value

  /** 消したシークレットを、版の履歴ごと戻す（金庫の管理の役割の人だけ. 値は返さないので再認証は求めない）. */
  def undeleteSecret(name: String, s: AuthSession, id: UUID): Res[SecretDto] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    path <- EitherT(store.undeleteSecret(v.id, id, s.user.name)).leftMap(AppError(_, None))
    _ <- audit(Caller.Person(s), v, "secret.undelete", Some(path), Json.obj("secretId" -> id.asJson))
    dto <- secretDto(v, path)
  } yield dto).value

  /** 前の版を消す（誤って入れた値・漏れた値を消す. 金庫の管理の役割の人だけ）. 今の版は消せない. */
  def deleteVersion(name: String, s: AuthSession, path: String, version: Int): Res[Unit] = (for {
    _ <- checkPath(path)
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin, Some(path))
    (id, _, _) <- secret(v, path)
    _ <- EitherT(store.deleteVersion(id, version)).leftMap(AppError(_, None))
    _ <- audit(Caller.Person(s), v, "secret.version_delete", Some(path), Json.obj("version" -> version.asJson))
  } yield ()).value

  /** 接頭辞の下をまとめて取り出す. 戻り値は (形式, 本文). */
  def env(name: String, c: Caller, prefix: String, format: String): Res[(EnvFormat, String)] = (for {
    _ <- check(Rules.pathPrefix(prefix), ErrorCode.PrefixInvalid)
    fmt <- EitherT.fromOption[IO](EnvFormat.parse(format), AppError(ErrorCode.EnvFormatInvalid, None))
    (v, _) <- open(name, c, VaultRole.Read, Some(prefix))
    (key, rows) <- lift(store.currentValues(v.id, prefix))
    k <- dek(v, key)
    plain <- rows.traverse((p, id, ver, enc) => decrypt(k, id, ver, enc).map(p -> _))
    entries <- fromEither(Secrets.envEntries(prefix, plain))
    // 後からシークレットを足す・消しても、そのとき何を取り出したかが分かるよう、パスも残す（値は残さない）
    _ <- audit(
      c,
      v,
      "secret.export",
      Some(prefix),
      Json.obj("count" -> entries.size.asJson, "format" -> fmt.name.asJson, "paths" -> rows.map(_._1).asJson)
    )
  } yield fmt -> fmt.render(entries)).value

  // ---------------------------------------------------------------- アクセストークン

  def tokens(name: String, s: AuthSession): Res[List[VaultTokenDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    ts <- lift(store.tokens(v.id))
  } yield ts).value

  def createToken(name: String, s: AuthSession, r: CreateVaultTokenReq): Res[CreatedVaultTokenDto] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    tname = r.name.trim
    prefix = r.pathPrefix.getOrElse("").trim
    _ <- Checks.nameAndExpiry(tname, r.expiresInDays).fold(EitherT.rightT[IO, AppError](()))(fail)
    _ <- check(Rules.pathPrefix(prefix), ErrorCode.PrefixInvalid)
    n <- lift(store.tokenCount(v.id))
    _ <- check(n < 100, ErrorCode.TokenTooMany)
    (token, shown) = VaultTokens.generate()
    info <- lift(store.createToken(
      v.id,
      tname,
      shown,
      sbirds.auth.Crypto.sha256(token),
      prefix,
      r.canWrite,
      s.user.id,
      Checks.expiresAt(r.expiresInDays)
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
    tname <- EitherT.fromOptionF(store.revokeToken(v.id, id), AppError(ErrorCode.TokenNotFound, None))
    _ <- audit(Caller.Person(s), v, "token.revoke", Some(id.toString), Json.obj("name" -> tname.asJson))
  } yield ()).value

  def audit(name: String, s: AuthSession, before: Option[Long], limit: Int): Res[List[AuditDto]] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    log <- lift(activity.auditLog(before, None, limit, Some(v.id)))
  } yield log).value

  // ---------------------------------------------------------------- 鍵の作り直し・親鍵の入れ替え

  /**
   * 金庫の鍵（DEK）を作り直し、すべての版を新しい鍵で暗号化し直す（金庫の管理の役割の人）.
   * 親鍵が漏れたときは、親鍵を入れ替えた後にこれを行う（前の親鍵と DB の写しから取り出せる前の DEK を使えなくする）.
   */
  def rotateKey(name: String, s: AuthSession): Res[Int] = (for {
    (v, _) <- open(name, Caller.Person(s), VaultRole.Admin)
    n <- attempt(store.rotateDek(v.id)(keys.rotateDek(v.id, _)))
    _ <- audit(Caller.Person(s), v, "vault.rotate_key", Some(name), Json.obj("versions" -> n.asJson))
  } yield n).value

  /** すべての金庫（消したものも）の鍵を作り直す（システム管理者）. 戻り値は (作り直した金庫の数, 失敗した数). */
  def rotateAllKeys(s: AuthSession): IO[(Int, Int)] =
    store.allDeks.flatMap(_.foldLeftM((0, 0)) {
      case ((done, failed), (id, _, _)) =>
        store.rotateDek(id)(keys.rotateDek(id, _)).attempt.map {
          case Right(_) => (done + 1, failed)
          case Left(_) => (done, failed + 1)
        }
    }).flatTap((done, failed) =>
      activity.audit(
        Some(s.user.id),
        s.viaString,
        "vault.rotate_key",
        Some("*"),
        Json.obj("vaults" -> done.asJson, "failed" -> failed.asJson)
      )
    )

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

object VaultService {

  /**
   * 呼び出し元の役割を決める（純粋な判定）. rs は人に与えた役割（本人とグループ）. 断るならそのコード.
   * 人: 役割が無ければ VaultNotFound（金庫があることを知らせない）、足りなければ VaultForbidden、APIキーで管理には admin スコープ.
   * トークン: ほかの金庫なら VaultNotFound、管理の操作は TokenNotAllowed、within が接頭辞の外なら TokenPathDenied.
   */
  def decide(c: Caller,
             vaultId: UUID,
             rs: List[String],
             need: String,
             within: Option[String]): Either[ErrorCode, String] = c match {
    case Caller.Person(s) =>
      for {
        role <- VaultRole.effective(rs).toRight(ErrorCode.VaultNotFound)
        _ <- Either.cond(VaultRole.atLeast(role, need), (), ErrorCode.VaultForbidden)
        _ <- Either.cond(need != VaultRole.Admin || s.hasAdminScope, (), ErrorCode.VaultForbidden)
      } yield role
    case Caller.Token(t) =>
      val role = if t.canWrite then VaultRole.Write else VaultRole.Read
      for {
        _ <- Either.cond(t.vaultId == vaultId, (), ErrorCode.VaultNotFound)
        _ <- Either.cond(need != VaultRole.Admin, (), ErrorCode.TokenNotAllowed)
        _ <- Either.cond(VaultRole.atLeast(role, need), (), ErrorCode.VaultForbidden)
        _ <- Either.cond(within.forall(t.allows), (), ErrorCode.TokenPathDenied)
      } yield role
  }
}

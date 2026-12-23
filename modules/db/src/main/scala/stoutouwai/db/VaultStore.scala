package stoutouwai.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import sbirds.shared.AppError
import stoutouwai.core.*
import stoutouwai.shared.*

import java.time.Instant
import java.util.UUID

/**
 * 金庫・メンバー・シークレット・版・アクセストークン. 値は暗号化したまま扱う（暗号化と復号は VaultService）.
 * 値を読み書きするときは、金庫の行をロック（for share）して金庫の鍵（VaultKey）を読む. 金庫の鍵の作り直し（rotateDek. for update）と
 * 同時に動いても、古い鍵で暗号化した値が書かれたり、作り直しの途中の鍵で読んだりしない.
 * ロックの順は「金庫の行 → シークレットの行」にそろえる（デッドロックを避ける）.
 */
final class VaultStore(xa: Transactor[IO]) extends TxStore(xa) {

  private def raise[A](c: ErrorCode): ConnectionIO[A] = doobie.free.connection.raiseError(AppError(c))

  /** 金庫の鍵を、金庫の行をロックして読む. */
  private def lockKey(vaultId: UUID): ConnectionIO[VaultKey] =
    sql"select dek_enc, kek_id from vault where id = $vaultId for share".query[VaultKey].unique

  // ---------------------------------------------------------------- 金庫

  /**
   * 金庫を作り、作った人を管理者にする. 同じ名前の金庫があれば VaultNameTaken、
   * 作った人の金庫（消したものを除く）が limit 個に達していれば VaultTooMany.
   */
  def createVault(v: Vault, createdBy: UUID, limit: Int = Rules.MaxVaultsPerUser): IO[Either[ErrorCode, Unit]] = tx(
    sql"""select exists(select 1 from vault where name = ${v.name} and deleted_at is null),
                 (select count(*)::int from vault where created_by = $createdBy and deleted_at is null)"""
      .query[(Boolean, Int)].unique.flatMap {
        case (true, _) => Left(ErrorCode.VaultNameTaken).pure[ConnectionIO]
        case (_, n) if n >= limit => Left(ErrorCode.VaultTooMany).pure[ConnectionIO]
        case _ =>
          sql"""insert into vault (id, name, description, dek_enc, kek_id, created_by)
                values (${v.id}, ${v.name}, ${v.description}, ${v.dekEnc}, ${v.kekId}, $createdBy)
                on conflict do nothing""".update.run.flatMap {
            case 0 => Left(ErrorCode.VaultNameTaken).pure[ConnectionIO] // 同時に同じ名前で作られた
            case _ =>
              sql"""insert into vault_member (id, vault_id, user_id, role)
                    values (${UUID.randomUUID()}, ${v.id}, $createdBy, 'admin')""".update.run.as(Right(()))
          }
      }
  )

  def findVault(name: String): IO[Option[Vault]] = tx(
    sql"select id, name, description, dek_enc, kek_id from vault where name = $name and deleted_at is null"
      .query[Vault].option
  )

  /** ユーザーに（本人か所属するグループに）与えた役割. */
  def roles(vaultId: UUID, userId: UUID): IO[List[String]] = tx(
    sql"""select role from vault_member where vault_id = $vaultId and
          (user_id = $userId or group_id in (select group_id from group_member where user_id = $userId))"""
      .query[String].to[List]
  )

  /**
   * 金庫の一覧と、その人の役割（人とグループの両方から）. 役割のある金庫だけ.
   * 更新日時は、金庫の変更とシークレットの変更の新しい方.
   */
  def listWithRoles(userId: UUID): IO[List[(VaultDto, List[String])]] = tx(
    sql"""select v.id, v.name, v.description,
                 coalesce(array_agg(m.role) filter (where m.role is not null), '{}'),
                 st.n, v.created_at, greatest(v.updated_at, st.last)
          from vault v
          left join lateral (
            select count(*)::int as n, max(s.updated_at) as last from secret s where s.vault_id = v.id and s.deleted_at is null
          ) st on true
          left join vault_member m on m.vault_id = v.id and
            (m.user_id = $userId or m.group_id in (select group_id from group_member where user_id = $userId))
          where v.deleted_at is null
          group by v.id, st.n, st.last
          having count(m.role) > 0
          order by v.name"""
      .query[(UUID, String, String, List[String], Int, Instant, Instant)].map((id, n, d, rs, c, ca, ua) =>
        VaultDto(id, n, d, "", c, ca, ua) -> rs
      ).to[List]
  )

  /** 管理画面: すべての金庫（戻せる期間の、消したものも）. visible は userId がメンバーか. */
  def adminList(userId: UUID, days: Int = Rules.DeletedKeepDays): IO[List[AdminVaultDto]] = tx(
    sql"""select v.id, v.name, (select count(*)::int from secret s where s.vault_id = v.id and s.deleted_at is null),
                 (select count(*)::int from vault_member m where m.vault_id = v.id),
                 (select count(*)::int from vault_member m join app_user u on u.id = m.user_id
                    where m.vault_id = v.id and m.role = 'admin' and not u.disabled and u.idp_revoked_at is null),
                 exists(select 1 from vault_member m where m.vault_id = v.id and
                   (m.user_id = $userId or m.group_id in (select group_id from group_member where user_id = $userId))),
                 v.deleted_at
          from vault v where v.deleted_at is null or v.deleted_at >= now() - make_interval(days => $days)
          order by v.deleted_at is not null, v.name""".query[AdminVaultDto].to[List]
  )

  /** シークレットの数・作った日時・最後に変わった日時（金庫かシークレットの新しい方）を 1 回で読む. */
  def summary(vaultId: UUID): IO[(Int, Instant, Instant)] = tx(
    sql"""select st.n, v.created_at, greatest(v.updated_at, st.last)
          from vault v, lateral (
            select count(*)::int as n, max(s.updated_at) as last from secret s where s.vault_id = v.id and s.deleted_at is null
          ) st
          where v.id = $vaultId""".query[(Int, Instant, Instant)].unique
  )

  def updateDescription(vaultId: UUID, d: String): IO[Unit] = tx(
    sql"update vault set description = $d, updated_at = now() where id = $vaultId".update.run.void
  )

  /** 金庫を消す（purgeDeleted で中身ごと消す. 同じ名前の金庫はすぐに作り直せる）. アクセストークンはすぐに失効させる. */
  def deleteVault(vaultId: UUID): IO[Unit] = tx(
    sql"update vault set deleted_at = now() where id = $vaultId".update.run *>
      sql"update vault_token set revoked_at = now() where vault_id = $vaultId and revoked_at is null".update.run.void
  )

  /**
   * 消してから days 日以内の金庫（戻せるもの）と、その人の役割（人とグループの両方から）. 役割のある金庫だけ.
   * 新しく消した順.
   */
  def deletedVaults(userId: UUID, days: Int = Rules.DeletedKeepDays)
    : IO[List[(DeletedVaultDto, List[String])]] = tx(
    sql"""select v.id, v.name, v.description,
                 coalesce(array_agg(m.role) filter (where m.role is not null), '{}'),
                 (select count(*)::int from secret s where s.vault_id = v.id and s.deleted_at is null),
                 v.deleted_at, v.deleted_at + make_interval(days => $days)
          from vault v
          left join vault_member m on m.vault_id = v.id and
            (m.user_id = $userId or m.group_id in (select group_id from group_member where user_id = $userId))
          where v.deleted_at >= now() - make_interval(days => $days)
          group by v.id
          having count(m.role) > 0
          order by v.deleted_at desc"""
      .query[(UUID, String, String, List[String], Int, Instant, Instant)].map((id, n, d, rs, c, da, pa) =>
        DeletedVaultDto(id, n, d, c, da, pa) -> rs
      ).to[List]
  )

  /** 消してから days 日以内の金庫（戻せるもの）. */
  def findDeletedVault(id: UUID, days: Int = Rules.DeletedKeepDays): IO[Option[Vault]] = tx(
    sql"""select id, name, description, dek_enc, kek_id from vault
          where id = $id and deleted_at >= now() - make_interval(days => $days)""".query[Vault].option
  )

  /**
   * 消した金庫を戻す（シークレット・版・メンバーは消したときのまま. 失効させたアクセストークンは戻さない）.
   * 戻せる期間を過ぎていれば VaultNotFound、同じ名前の金庫があれば VaultRestoreNameTaken、
   * 作った人の金庫が limit 個に達していれば VaultTooMany.
   */
  def undeleteVault(id: UUID, days: Int = Rules.DeletedKeepDays, limit: Int = Rules.MaxVaultsPerUser)
    : IO[Either[ErrorCode, Unit]] = tx(
    sql"""select name, created_by from vault where id = $id and deleted_at >= now() - make_interval(days => $days)
          for update""".query[(String, Option[UUID])].option.flatMap {
      case None => Left(ErrorCode.VaultNotFound).pure[ConnectionIO]
      case Some((name, by)) =>
        sql"""select exists(select 1 from vault where name = $name and deleted_at is null),
                     (select count(*)::int from vault where created_by = $by and deleted_at is null)"""
          .query[(Boolean, Int)].unique.flatMap {
            case (true, _) => Left(ErrorCode.VaultRestoreNameTaken).pure[ConnectionIO]
            case (_, n) if n >= limit => Left(ErrorCode.VaultTooMany).pure[ConnectionIO]
            case _ =>
              // 同時に同じ名前で作られたときは、一意の索引で断られる
              sql"update vault set deleted_at = null, updated_at = now() where id = $id".update.run
                .attemptSomeSqlState { case doobie.postgres.sqlstate.class23.UNIQUE_VIOLATION =>
                  ErrorCode.VaultRestoreNameTaken
                }.map(_.void)
          }
    }
  )

  // ---------------------------------------------------------------- メンバー

  def members(vaultId: UUID): IO[List[MemberDto]] = tx(
    sql"""select u.id, u.name, u.avatar_url, coalesce(u.service, false), g.name, m.role from vault_member m
          left join app_user u on u.id = m.user_id left join user_group g on g.id = m.group_id
          where m.vault_id = $vaultId order by m.group_id is not null, coalesce(u.name, g.name)"""
      .query[(Option[UUID], Option[String], Option[String], Boolean, Option[String], String)]
      .map((uid, un, ua, sv, gn, role) =>
        MemberDto((uid, un).mapN((i, n) => UserBrief(i, n, ua, sv)), gn, role)
      ).to[List]
  )

  /** メンバーを置き換える（グループは名前で指定し、まだ無ければ作る）. 指定したユーザーが居なければ false. */
  def setMembers(vaultId: UUID, ms: List[(Option[UUID], Option[String], String)]): IO[Boolean] = tx {
    val userIds = ms.flatMap(_._1).distinct
    for {
      found <- userIds.toNel.fold(0.pure[ConnectionIO])(ids =>
        (fr"select count(*)::int from app_user where" ++ Fragments.in(fr"id", ids)).query[Int].unique
      )
      ok <- if found != userIds.size then false.pure[ConnectionIO]
      else
        for {
          _ <- sql"delete from vault_member where vault_id = $vaultId".update.run
          _ <- ms.traverse_ {
            case (Some(u), _, role) =>
              sql"""insert into vault_member (id, vault_id, user_id, role) values (${UUID.randomUUID()}, $vaultId, $u, $role)
                    on conflict do nothing""".update.run
            case (None, Some(g), role) =>
              sql"""insert into user_group (id, name) values (${UUID.randomUUID()}, $g)
                    on conflict (name) do update set name = excluded.name returning id""".query[UUID].unique.flatMap(
                gid =>
                  sql"""insert into vault_member (id, vault_id, group_id, role) values (${UUID.randomUUID()}, $vaultId, $gid, $role)
                      on conflict do nothing""".update.run
              )
            case _ => 0.pure[ConnectionIO]
          }
          _ <- sql"update vault set updated_at = now() where id = $vaultId".update.run
        } yield true
    } yield ok
  }

  // ---------------------------------------------------------------- シークレット

  def secrets(vaultId: UUID, prefix: String): IO[List[SecretDto]] = tx(
    sql"""select path, description, current_version, updated_at, updated_by from secret
          where vault_id = $vaultId and deleted_at is null and starts_with(path, $prefix) order by path"""
      .query[SecretDto].to[List]
  )

  /** 1 つのシークレットの情報（値は含まない）. */
  def secret(vaultId: UUID, path: String): IO[Option[SecretDto]] = tx(
    sql"""select path, description, current_version, updated_at, updated_by from secret
          where vault_id = $vaultId and path = $path and deleted_at is null""".query[SecretDto].option
  )

  /** シークレットの ID・今の版・説明. */
  def findSecret(vaultId: UUID, path: String): IO[Option[(UUID, Int, String)]] = tx(
    sql"""select id, current_version, description from secret
          where vault_id = $vaultId and path = $path and deleted_at is null""".query[(UUID, Int, String)].option
  )

  /** 版の暗号文と、それを復号する金庫の鍵. */
  def versionValue(vaultId: UUID, secretId: UUID, version: Int): IO[Option[(VaultKey, Array[Byte])]] = tx(
    lockKey(vaultId).flatMap(k =>
      sql"select value_enc from secret_version where secret_id = $secretId and version = $version"
        .query[Array[Byte]].option.map(_.map(k -> _))
    )
  )

  /**
   * 新しい版を書く（無ければシークレットを作る）. 暗号化は seal（金庫の鍵と、AAD に入れるシークレットの ID と版の番号が決まってから呼ぶ.
   * 金庫の鍵を取り出せなければ None を返し、SecretDecryptFailed で失敗する）.
   * 無ければ版 0 の行を作り（同じパスの同時の作成は、一意の索引で片方が待ってから何もしない）、行をロックして版を 1 つ進める.
   * 新しく作るとき、金庫のシークレットが maxSecrets 件を超えるなら SecretTooMany. 版は新しい方から maxVersions 個だけ残す.
   * description は Some のときだけ変える. 戻り値は 版の番号 と、新しく作ったか.
   */
  def writeVersion(vaultId: UUID,
                   path: String,
                   description: Option[String],
                   by: String,
                   seal: (VaultKey, UUID, Int) => Option[Array[Byte]],
                   maxSecrets: Int = Rules.MaxSecretsPerVault,
                   maxVersions: Int = Rules.MaxVersions): IO[(Int, Boolean)] = tx(for {
    key <- lockKey(vaultId)
    created <- sql"""insert into secret (id, vault_id, path, description, current_version, updated_by)
                     values (${UUID.randomUUID()}, $vaultId, $path, ${description.getOrElse("")}, 0, $by)
                     on conflict (vault_id, path) where deleted_at is null do nothing""".update.run.map(_ == 1)
    n <- if created then
      sql"select count(*)::int from secret where vault_id = $vaultId and deleted_at is null".query[Int].unique
    else 0.pure[ConnectionIO]
    _ <- if n > maxSecrets then raise[Unit](ErrorCode.SecretTooMany) else ().pure[ConnectionIO]
    row <-
      sql"""select id, current_version from secret where vault_id = $vaultId and path = $path and deleted_at is null
                 for update""".query[(UUID, Int)].unique
    (id, cur) = row
    v = cur + 1
    enc <- seal(key, id, v).fold(raise[Array[Byte]](ErrorCode.SecretDecryptFailed))(_.pure[ConnectionIO])
    _ <-
      sql"insert into secret_version (secret_id, version, value_enc, created_by) values ($id, $v, $enc, $by)"
        .update.run
    _ <- sql"delete from secret_version where secret_id = $id and version <= ${v - maxVersions}".update.run
    _ <-
    (fr"update secret set current_version = $v, updated_at = now(), updated_by = $by" ++
      description.fold(Fragment.empty)(d => fr", description = $d") ++ fr"where id = $id").update.run
  } yield (v, created))

  def updateSecretDescription(secretId: UUID, d: String, by: String): IO[Unit] = tx(
    sql"update secret set description = $d, updated_at = now(), updated_by = $by where id = $secretId".update.run.void
  )

  /** 消す（purgeDeleted で本当に消す）. 金庫の更新日時も進める（ロックの順をそろえるため、金庫の行を先に変える）. */
  def deleteSecret(secretId: UUID): IO[Unit] = tx(
    sql"update vault set updated_at = now() where id = (select vault_id from secret where id = $secretId)".update.run *>
      sql"update secret set deleted_at = now() where id = $secretId".update.run.void
  )

  /** 消してから days 日以内のシークレット（戻せるもの. 値は含まない）. 新しく消した順. */
  def deletedSecrets(vaultId: UUID, days: Int = Rules.DeletedKeepDays): IO[List[DeletedSecretDto]] = tx(
    sql"""select id, path, description, current_version, deleted_at, deleted_at + make_interval(days => $days)
          from secret where vault_id = $vaultId and deleted_at >= now() - make_interval(days => $days)
          order by deleted_at desc, path""".query[DeletedSecretDto].to[List]
  )

  /**
   * 消したシークレットを戻す（版の履歴も戻る）. 戻せる期間を過ぎていれば SecretNotFound、同じパスのシークレットがあれば
   * SecretRestorePathTaken、金庫のシークレットが maxSecrets 件に達していれば SecretTooMany. 戻り値はパス.
   * 金庫の行を先にロックする（同じパスへの書き込み〈writeVersion. 金庫の行を for share〉と順に動き、一意の索引に当たらない）.
   */
  def undeleteSecret(vaultId: UUID,
                     secretId: UUID,
                     by: String,
                     days: Int = Rules.DeletedKeepDays,
                     maxSecrets: Int = Rules.MaxSecretsPerVault): IO[Either[ErrorCode, String]] = tx(
    sql"update vault set updated_at = now() where id = $vaultId".update.run *>
      sql"""select path from secret where id = $secretId and vault_id = $vaultId
            and deleted_at >= now() - make_interval(days => $days) for update""".query[String].option.flatMap {
        case None => Left(ErrorCode.SecretNotFound).pure[ConnectionIO]
        case Some(path) =>
          sql"""select exists(select 1 from secret where vault_id = $vaultId and path = $path and deleted_at is null),
                       (select count(*)::int from secret where vault_id = $vaultId and deleted_at is null)"""
            .query[(Boolean, Int)].unique.flatMap {
              case (true, _) => Left(ErrorCode.SecretRestorePathTaken).pure[ConnectionIO]
              case (_, n) if n >= maxSecrets => Left(ErrorCode.SecretTooMany).pure[ConnectionIO]
              case _ =>
                sql"""update secret set deleted_at = null, updated_at = now(), updated_by = $by
                      where id = $secretId""".update.run.as(Right(path))
            }
      }
  )

  /** 前の版を消す（誤って入れた値・漏れた値を消すため）. 今の版は消せない. */
  def deleteVersion(secretId: UUID, version: Int): IO[Either[ErrorCode, Unit]] = tx(
    sql"select current_version from secret where id = $secretId for update".query[Int].unique.flatMap {
      case cur if cur == version => Left(ErrorCode.VersionIsCurrent).pure[ConnectionIO]
      case _ =>
        sql"delete from secret_version where secret_id = $secretId and version = $version".update.run.map(n =>
          Either.cond(n > 0, (), ErrorCode.VersionNotFound)
        )
    }
  )

  def versions(secretId: UUID): IO[List[VersionDto]] = tx(
    sql"""select v.version, v.created_at, v.created_by, v.version = s.current_version
          from secret_version v join secret s on s.id = v.secret_id
          where v.secret_id = $secretId order by v.version desc""".query[VersionDto].to[List]
  )

  /** 接頭辞の下の、今の版の暗号文（まとめて取り出す）と金庫の鍵. 暗号文は (パス, シークレットの ID, 版, 暗号文). */
  def currentValues(vaultId: UUID, prefix: String): IO[(VaultKey, List[(String, UUID, Int, Array[Byte])])] = tx(
    lockKey(vaultId).flatMap(k =>
      sql"""select s.path, s.id, s.current_version, v.value_enc from secret s
            join secret_version v on v.secret_id = s.id and v.version = s.current_version
            where s.vault_id = $vaultId and s.deleted_at is null and starts_with(s.path, $prefix) order by s.path"""
        .query[(String, UUID, Int, Array[Byte])].to[List].map(k -> _)
    )
  )

  // ---------------------------------------------------------------- アクセストークン

  private val tokenCols =
    fr"""t.id, t.name, t.prefix, t.path_prefix, t.can_write, t.created_at, u.id, u.name, u.avatar_url,
         t.expires_at, t.last_used_at"""

  private type TokenRow =
    (
      UUID,
      String,
      String,
      String,
      Boolean,
      Instant,
      Option[UUID],
      Option[String],
      Option[String],
      Option[Instant],
      Option[Instant]
    )

  private def tokenDto(r: TokenRow): VaultTokenDto =
    VaultTokenDto(r._1, r._2, r._3, r._4, r._5, r._6, (r._7, r._8).mapN((i, n) => UserBrief(i, n, r._9)), r._10, r._11)

  def tokens(vaultId: UUID): IO[List[VaultTokenDto]] = tx(
    (fr"select" ++ tokenCols ++ fr"""from vault_token t left join app_user u on u.id = t.created_by
          where t.vault_id = $vaultId and t.revoked_at is null order by t.created_at desc""")
      .query[TokenRow].map(tokenDto).to[List]
  )

  def tokenCount(vaultId: UUID): IO[Int] = tx(
    sql"select count(*)::int from vault_token where vault_id = $vaultId and revoked_at is null".query[Int].unique
  )

  def createToken(vaultId: UUID,
                  name: String,
                  prefix: String,
                  hash: Array[Byte],
                  pathPrefix: String,
                  canWrite: Boolean,
                  createdBy: UUID,
                  expires: Option[Instant]): IO[VaultTokenDto] = tx {
    val id = UUID.randomUUID()
    sql"""insert into vault_token (id, vault_id, name, prefix, token_hash, path_prefix, can_write, created_by, expires_at)
          values ($id, $vaultId, $name, $prefix, $hash, $pathPrefix, $canWrite, $createdBy, $expires)""".update.run *>
      (fr"select" ++ tokenCols ++ fr"from vault_token t left join app_user u on u.id = t.created_by where t.id = $id")
        .query[TokenRow].map(tokenDto).unique
  }

  /** 失効させ、トークンの名前を返す（無ければ None）. */
  def revokeToken(vaultId: UUID, id: UUID): IO[Option[String]] = tx(
    sql"""update vault_token set revoked_at = now() where id = $id and vault_id = $vaultId and revoked_at is null
          returning name""".query[String].option
  )

  /** 有効なトークン（消した金庫のものは失効済み）. 最終使用日時は1分単位で記録する. */
  def findToken(hash: Array[Byte], now: Instant): IO[Option[VaultToken]] = tx(
    sql"""select t.id, t.vault_id, t.name, t.path_prefix, t.can_write from vault_token t
          where t.token_hash = $hash and t.revoked_at is null and (t.expires_at is null or t.expires_at > $now)"""
      .query[VaultToken].option.flatTap(_.traverse_(t =>
        sql"""update vault_token set last_used_at = $now
              where id = ${t.id} and (last_used_at is null or last_used_at < $now - interval '1 minute')""".update.run
      ))
  )

  // ---------------------------------------------------------------- 親鍵の入れ替え・掃除

  /** すべての金庫の鍵（消したものも. 消してから本当に消すまでの間に戻しても読めるようにしておくため）. */
  def allDeks: IO[List[(UUID, String, Array[Byte])]] = tx(
    sql"select id, kek_id, dek_enc from vault".query[(UUID, String, Array[Byte])].to[List]
  )

  def replaceDek(vaultId: UUID, oldKekId: String, enc: Array[Byte], kekId: String): IO[Boolean] = tx(
    sql"update vault set dek_enc = $enc, kek_id = $kekId where id = $vaultId and kek_id = $oldKekId".update.run.map(_ >
      0)
  )

  /**
   * 金庫の鍵（DEK）を作り直し、すべての版（消したシークレットのものも）を新しい鍵で暗号化し直す. 1 つのトランザクションで、金庫の行をロックする.
   * plan は今の鍵から、新しい鍵と値を暗号化し直す関数を作る（今の鍵を取り出せなければ None で DekRotateFailed）.
   * 版はシークレットごとに読む（全部の値を一度にメモリに載せない）. 戻り値は暗号化し直した版の数.
   */
  def rotateDek(vaultId: UUID)(
    plan: VaultKey => Option[(VaultKey, (UUID, Int, Array[Byte]) => Option[Array[Byte]])]): IO[Int] = tx(for {
    cur <- sql"select dek_enc, kek_id from vault where id = $vaultId for update".query[VaultKey].unique
    (next, reseal) <- plan(cur).fold(raise[(VaultKey, (UUID, Int, Array[Byte]) => Option[Array[Byte]])](
      ErrorCode.DekRotateFailed
    ))(_.pure[ConnectionIO])
    ids <- sql"select id from secret where vault_id = $vaultId".query[UUID].to[List]
    n <- ids.foldLeftM(0) { (acc, sid) =>
      sql"select version, value_enc from secret_version where secret_id = $sid".query[(Int, Array[Byte])].to[List]
        .flatMap(rows =>
          rows.traverse_ { (ver, enc) =>
            reseal(sid, ver, enc).fold(raise[Int](ErrorCode.DekRotateFailed))(e =>
              sql"update secret_version set value_enc = $e where secret_id = $sid and version = $ver".update.run
            )
          }.as(acc + rows.size)
        )
    }
    _ <- sql"update vault set dek_enc = ${next.dekEnc}, kek_id = ${next.kekId} where id = $vaultId".update.run
  } yield n)

  /** 消してから days 日たった金庫とシークレットを消す. */
  def purgeDeleted(days: Int): IO[Int] = tx(
    for {
      a <- sql"delete from vault where deleted_at < now() - make_interval(days => $days)".update.run
      b <- sql"delete from secret where deleted_at < now() - make_interval(days => $days)".update.run
    } yield a + b
  )
}

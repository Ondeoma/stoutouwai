package stoutouwai.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import stoutouwai.core.*
import stoutouwai.shared.*

import java.time.Instant
import java.util.UUID

/** 金庫・メンバー・シークレット・版・アクセストークン. 値は暗号化したまま扱う（暗号化と復号は VaultService）. */
final class VaultStore(xa: Transactor[IO]) extends TxStore(xa) {

  // ---------------------------------------------------------------- 金庫

  /** 金庫を作り、作った人を管理者にする. 同じ名前の金庫があれば false. */
  def createVault(v: Vault, createdBy: UUID): IO[Boolean] = tx(
    sql"select exists(select 1 from vault where name = ${v.name} and deleted_at is null)".query[Boolean].unique.flatMap {
      case true => false.pure[ConnectionIO]
      case false =>
        sql"""insert into vault (id, name, description, dek_enc, kek_id, created_by)
              values (${v.id}, ${v.name}, ${v.description}, ${v.dekEnc}, ${v.kekId}, $createdBy)""".update.run *>
          sql"""insert into vault_member (id, vault_id, user_id, role)
                values (${UUID.randomUUID()}, ${v.id}, $createdBy, 'admin')""".update.run.as(true)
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

  /** 金庫の一覧と、それぞれでユーザーに与えた役割（役割が無いものも含む. 絞るのは呼ぶ側）. */
  /**
   * 金庫の一覧と、その人の役割（人とグループの両方から）. システム管理者でなければ、役割のある金庫だけ.
   * 更新日時は、金庫の変更とシークレットの変更の新しい方.
   */
  def listWithRoles(userId: UUID, isAdmin: Boolean): IO[List[(VaultDto, List[String])]] = tx(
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
          having $isAdmin or count(m.role) > 0
          order by v.name"""
      .query[(UUID, String, String, List[String], Int, Instant, Instant)].map((id, n, d, rs, c, ca, ua) =>
        VaultDto(id, n, d, "", c, ca, ua) -> rs
      ).to[List]
  )

  def secretCount(vaultId: UUID): IO[Int] = tx(
    sql"select count(*)::int from secret where vault_id = $vaultId and deleted_at is null".query[Int].unique
  )

  /** 作った日時と、最後に変わった日時（金庫かシークレットの新しい方）. */
  def times(vaultId: UUID): IO[(Instant, Instant)] = tx(
    sql"""select v.created_at,
                 greatest(v.updated_at, (select max(s.updated_at) from secret s where s.vault_id = v.id and s.deleted_at is null))
          from vault v where v.id = $vaultId""".query[(Instant, Instant)].unique
  )

  def updateDescription(vaultId: UUID, d: String): IO[Unit] = tx(
    sql"update vault set description = $d, updated_at = now() where id = $vaultId".update.run.void
  )

  /** 金庫を消す（30日後に中身ごと消す. 同じ名前の金庫はすぐに作り直せる）. アクセストークンはすぐに失効させる. */
  def deleteVault(vaultId: UUID): IO[Unit] = tx(
    sql"update vault set deleted_at = now() where id = $vaultId".update.run *>
      sql"update vault_token set revoked_at = now() where vault_id = $vaultId and revoked_at is null".update.run.void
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

  /** シークレットの ID・今の版・説明. */
  def findSecret(vaultId: UUID, path: String): IO[Option[(UUID, Int, String)]] = tx(
    sql"""select id, current_version, description from secret
          where vault_id = $vaultId and path = $path and deleted_at is null""".query[(UUID, Int, String)].option
  )

  def versionValue(secretId: UUID, version: Int): IO[Option[Array[Byte]]] = tx(
    sql"select value_enc from secret_version where secret_id = $secretId and version = $version"
      .query[Array[Byte]].option
  )

  /**
   * 新しい版を書く（無ければシークレットを作る）. 暗号化は seal（シークレットの ID と版の番号を AAD に入れるため、決まってから呼ぶ）.
   * 無ければ版 0 の行を作り（同じパスの同時の作成は、一意の索引で片方が待ってから何もしない）、行をロックして版を 1 つ進める.
   * description は Some のときだけ変える. 戻り値は 版の番号 と、新しく作ったか.
   */
  def writeVersion(vaultId: UUID,
                   path: String,
                   description: Option[String],
                   by: String,
                   seal: (UUID, Int) => Array[Byte]): IO[(Int, Boolean)] = tx(for {
    created <- sql"""insert into secret (id, vault_id, path, description, current_version, updated_by)
                     values (${UUID.randomUUID()}, $vaultId, $path, ${description.getOrElse("")}, 0, $by)
                     on conflict (vault_id, path) where deleted_at is null do nothing""".update.run.map(_ == 1)
    row <-
      sql"""select id, current_version from secret where vault_id = $vaultId and path = $path and deleted_at is null
                 for update""".query[(UUID, Int)].unique
    (id, cur) = row
    v = cur + 1
    _ <-
      sql"insert into secret_version (secret_id, version, value_enc, created_by) values ($id, $v, ${seal(id, v)}, $by)"
        .update.run
    _ <-
    (fr"update secret set current_version = $v, updated_at = now(), updated_by = $by" ++
      description.fold(Fragment.empty)(d => fr", description = $d") ++ fr"where id = $id").update.run
  } yield (v, created))

  def updateSecretDescription(secretId: UUID, d: String, by: String): IO[Unit] = tx(
    sql"update secret set description = $d, updated_at = now(), updated_by = $by where id = $secretId".update.run.void
  )

  /** 消す（30 日後に purgeDeleted で本当に消す）. 金庫の更新日時も進める. */
  def deleteSecret(secretId: UUID): IO[Unit] = tx(
    sql"update secret set deleted_at = now() where id = $secretId".update.run *>
      sql"update vault set updated_at = now() where id = (select vault_id from secret where id = $secretId)".update.run.void
  )

  def versions(secretId: UUID): IO[List[VersionDto]] = tx(
    sql"""select v.version, v.created_at, v.created_by, v.version = s.current_version
          from secret_version v join secret s on s.id = v.secret_id
          where v.secret_id = $secretId order by v.version desc""".query[VersionDto].to[List]
  )

  /** 接頭辞の下の、今の版の暗号文（まとめて取り出す）. (パス, シークレットの ID, 版, 暗号文). */
  def currentValues(vaultId: UUID, prefix: String): IO[List[(String, UUID, Int, Array[Byte])]] = tx(
    sql"""select s.path, s.id, s.current_version, v.value_enc from secret s
          join secret_version v on v.secret_id = s.id and v.version = s.current_version
          where s.vault_id = $vaultId and s.deleted_at is null and starts_with(s.path, $prefix) order by s.path"""
      .query[(String, UUID, Int, Array[Byte])].to[List]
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

  def revokeToken(vaultId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update vault_token set revoked_at = now() where id = $id and vault_id = $vaultId and revoked_at is null"
      .update.run.map(_ > 0)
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

  /** すべての金庫の鍵（消したものも. 30日の間は復元できるようにしておくため）. */
  def allDeks: IO[List[(UUID, String, Array[Byte])]] = tx(
    sql"select id, kek_id, dek_enc from vault".query[(UUID, String, Array[Byte])].to[List]
  )

  def replaceDek(vaultId: UUID, oldKekId: String, enc: Array[Byte], kekId: String): IO[Boolean] = tx(
    sql"update vault set dek_enc = $enc, kek_id = $kekId where id = $vaultId and kek_id = $oldKekId".update.run.map(_ >
      0)
  )

  /** 消してから days 日たった金庫とシークレットを消す. */
  def purgeDeleted(days: Int): IO[Int] = tx(
    for {
      a <- sql"delete from vault where deleted_at < now() - make_interval(days => $days)".update.run
      b <- sql"delete from secret where deleted_at < now() - make_interval(days => $days)".update.run
    } yield a + b
  )
}

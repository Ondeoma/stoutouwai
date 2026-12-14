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

/** ユーザー・グループ・セッション・ログイン途中の状態・APIキー。 */
final class UserStore(xa: Transactor[IO]) extends TxStore(xa) {

  private val userCols = fr"u.id, u.sub, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.timezone, u.service"

  // ---------------------------------------------------------------- ユーザー

  /**
   * ログイン時に作成・更新する。アイコン（avatar）は IdP（sruru）で登録したもの（picture）をそのまま写す。IdP で外されていたら（None）こちらも外す。
   * timezone は新しく作るときだけ使う。サービスアカウントと同じ sub ではログインさせない（None）。
   * IdP で止めた印も外す（ログインできたのは、IdP が使ってよいと判断したため. 管理者の disabled は変えない）。
   */
  def upsert(sub: String,
             name: String,
             email: Option[String],
             avatar: Option[String],
             timezone: String = "Asia/Tokyo"): IO[Option[User]] = tx(
    sql"""insert into app_user (id, sub, name, email, avatar_url, timezone, last_login_at)
          values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, $timezone, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email, avatar_url = excluded.avatar_url,
            last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          where not app_user.service
          returning id, sub, name, email, avatar_url, is_admin, disabled, timezone, service""".query[User].option
  )

  /**
   * まだログインしたことのない IdP の利用者を、金庫のメンバーの候補に出せるよう先に登録する（すでにあれば何もしない）。
   * ログインしたときに upsert が名前・アイコン・最後のログインを入れる。
   */
  def preRegister(sub: String, name: String, email: Option[String]): IO[Unit] = tx(
    sql"""insert into app_user (id, sub, name, email) values (${UUID.randomUUID()}, $sub, $name, $email)
          on conflict (sub) do nothing""".update.run
  ).void

  /** サービスアカウントを作る（sub は service:<ID>. IdP からはログインできない）. */
  def createService(name: String): IO[User] = {
    val id = UUID.randomUUID()
    tx(sql"""insert into app_user (id, sub, name, service) values ($id, ${s"service:$id"}, $name, true)
             returning id, sub, name, email, avatar_url, is_admin, disabled, timezone, service""".query[User].unique)
  }

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  def findC(id: UUID): ConnectionIO[Option[User]] =
    (fr"select" ++ userCols ++ fr"from app_user u where u.id = $id").query[User].option

  /** ログイン時に IdP の groups クレームで所属を置き換える。 */
  def syncGroups(userId: UUID, names: List[String]): IO[Unit] = tx {
    val ns = names.map(_.trim).filter(_.nonEmpty).distinct
    for {
      ids <- ns.traverse(n =>
        sql"""insert into user_group (id, name) values (${UUID.randomUUID()}, $n)
              on conflict (name) do update set name = excluded.name returning id""".query[UUID].unique
      )
      _ <- sql"delete from group_member where user_id = $userId".update.run
      _ <- ids.traverse_(g =>
        sql"insert into group_member (group_id, user_id) values ($g, $userId) on conflict do nothing".update.run
      )
    } yield ()
  }

  /** 一覧（管理画面・編集できる人の候補）。q で名前・メールアドレスを絞る。 */
  def list(q: Option[String], includeDisabled: Boolean, limit: Int = 500): IO[List[UserDto]] = tx {
    val where = List(
      q.map(_.trim).filter(_.nonEmpty).map(s =>
        fr"(u.name ilike ${Sql.containing(s)} or u.email ilike ${Sql.containing(s)})"
      ),
      Option.when(!includeDisabled)(fr"not u.disabled and u.idp_revoked_at is null")
    ).flatten
    (fr"""select u.id, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.last_login_at, u.service, u.idp_revoked_at is not null,
                 coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')
          from app_user u""" ++ Sql.whereAnd(where) ++ fr"order by u.name limit $limit")
      .query[(
        UUID,
        String,
        Option[String],
        Option[String],
        Boolean,
        Boolean,
        Option[Instant],
        Boolean,
        Boolean,
        List[String]
      )]
      .map((id, n, e, a, ad, d, l, sv, ir, g) => UserDto(id, n, e, a, ad, d, l, g, sv, ir)).to[List]
  }

  def update(id: UUID, isAdmin: Option[Boolean], disabled: Option[Boolean]): IO[Boolean] = tx {
    val sets = List(isAdmin.map(v => fr"is_admin = $v"), disabled.map(v => fr"disabled = $v")).flatten
    if sets.isEmpty then findC(id).map(_.isDefined)
    else
      for {
        n <- (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run
        _ <- if disabled.contains(true) then sql"delete from session where user_id = $id".update.run
        else 0.pure[ConnectionIO]
      } yield n > 0
  }

  // ---------------------------------------------------------------- IdP（sruru）で止める・戻す

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql(skip = Some("service"))

  /**
   * IdP で止める: 印を付け（付いていれば時刻は変えない）、画面のセッションを消す. 人の API キーは消さず、使うたびに印を見て断る.
   * 何度呼んでも同じ結果になる. 知らない sub・サービスアカウントは何もしない.
   */
  def idpRevoke(sub: String, reason: String): IO[Unit] = tx(idp.revoke(sub, reason)).void

  /** IdP で止めた印だけを外す（管理者の disabled は変えない）. */
  def idpRestore(sub: String): IO[Unit] = tx(idp.restore(sub)).void

  /** IdP（sruru）の利用者の sub の一覧（照らし合わせ用. 止めた人も含める. サービスアカウント・開発用のログインの人は除く）. */
  def idpSubs: IO[List[String]] = tx(idp.subs())

  // ---------------------------------------------------------------- セッション

  /**
   * セッションを作る. claims は IdP の ID トークンから要る項目だけを抜いたもの（LoginResult.sessionClaims. 開発用のログインでは None）.
   * authTime は IdP で本人が最後に認証した時刻（値の表示の前の再認証の確かめに使う）.
   */
  def createSession(hash: Array[Byte],
                    userId: UUID,
                    expires: Instant,
                    claims: Option[String],
                    authTime: Option[Instant]): IO[Unit] = tx(
    sql"""insert into session (token_hash, user_id, expires_at, sso_claims, auth_time)
          values ($hash, $userId, $expires, $claims, $authTime)""".update.run.void
  )

  /** ユーザーと所属するグループを1回で読む列（u は app_user。グループは名前の順）。 */
  private val userWithGroups = userCols ++
    fr""",
    coalesce((select array_agg(g.id order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
    coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}')"""

  private def withGroups(u: User, ids: List[UUID], names: List[String]): (User, List[Group]) =
    (u, ids.zip(names).map(Group(_, _)))

  /** 有効なセッションのユーザー・グループと、IdP で本人が最後に認証した時刻. */
  def findSession(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group], Option[Instant])]] = tx(
    (fr"select" ++ userWithGroups ++ fr""", s.auth_time from session s join app_user u on u.id = s.user_id
      where s.token_hash = $hash and s.expires_at > $now and not u.disabled and u.idp_revoked_at is null""")
      .query[(User, List[UUID], List[String], Option[Instant])].option.map(_.map { (u, ids, names, at) =>
        val (user, gs) = withGroups(u, ids, names)
        (user, gs, at)
      })
  )

  /** セッションに持った IdP の項目（アプリの一覧・アカウントの確かめ. AppNames.fromStored で読む）. */
  def sessionClaims(hash: Array[Byte]): IO[Option[String]] =
    tx(sql"select coalesce(sso_claims, id_token) from session where token_hash = $hash".query[Option[
      String
    ]].option.map(_.flatten))

  def deleteSession(hash: Array[Byte]): IO[Unit] = tx(sql"delete from session where token_hash = $hash".update.run.void)

  def purgeExpired(now: Instant): IO[Unit] = tx(sql"delete from session where expires_at < $now".update.run *>
    sql"delete from login_state where created_at < now() - interval '1 hour'".update.run.void)

  // ---------------------------------------------------------------- ログイン途中の状態（OIDC）

  def saveLoginState(state: String, verifier: String, nonce: String, returnTo: String): IO[Unit] = tx(
    sql"insert into login_state (state, verifier, nonce, return_to) values ($state, $verifier, $nonce, $returnTo)".update.run.void
  )

  /** 取り出して消す（1回だけ使える）。 */
  def takeLoginState(state: String): IO[Option[(String, String, String)]] = tx(
    sql"""delete from login_state where state = $state and created_at > now() - interval '15 minutes'
          returning verifier, nonce, return_to""".query[(String, String, String)].option
  )

  // ---------------------------------------------------------------- APIキー

  def createKey(userId: UUID,
                name: String,
                prefix: String,
                hash: Array[Byte],
                scopes: List[String],
                expires: Option[Instant]): IO[ApiKeyDto] = tx(
    sql"""insert into api_key (id, user_id, name, prefix, key_hash, scopes, expires_at)
          values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, ${scopes.toArray}, $expires)
          returning id, name, prefix, scopes, created_at, expires_at, last_used_at""".query[ApiKeyDto].unique
  )

  def keys(userId: UUID): IO[List[ApiKeyDto]] = tx(
    sql"""select id, name, prefix, scopes, created_at, expires_at, last_used_at from api_key
          where user_id = $userId and revoked_at is null order by created_at desc""".query[ApiKeyDto].to[List]
  )

  def revokeKey(userId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update api_key set revoked_at = now() where id = $id and user_id = $userId and revoked_at is null".update.run.map(
      _ > 0
    )
  )

  /**
   * 有効なキー（ユーザー・グループ・キーの ID・スコープ）。最終使用日時は1分単位で記録する。
   * 人（サービスアカウントでない）のキーは、持ち主が idleDays 日以内に IdP からログインしているときだけ使える
   * （IdP で外された人・グループの変更を、ログインしないままキーで使い続けさせない. 0 なら確かめない）。
   */
  def findKey(hash: Array[Byte], now: Instant, idleDays: Int = 0): IO[Option[(User, List[Group], UUID, List[String])]] =
    tx(
      (fr"select k.id, k.scopes," ++ userWithGroups ++
        fr"""from api_key k join app_user u on u.id = k.user_id
      where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now)
        and not u.disabled and u.idp_revoked_at is null
        and ($idleDays <= 0 or u.service or u.last_login_at > $now - make_interval(days => $idleDays))""")
        .query[(UUID, List[String], User, List[UUID], List[String])].option.flatMap {
          case None => none.pure[ConnectionIO]
          case Some((kid, scopes, u, gids, gnames)) =>
            val (user, gs) = withGroups(u, gids, gnames)
            sql"update api_key set last_used_at = $now where id = $kid and (last_used_at is null or last_used_at < $now - interval '1 minute')"
              .update.run.as(Some((user, gs, kid, scopes)))
        }
    )
}

package stoutouwai.core

import java.time.Instant
import java.util.UUID

/** APIキーのスコープ。 */
enum Scope {
  case Read, Write, Admin
}

object Scope {
  def parse(s: String): Option[Scope] = s.trim.toLowerCase match {
    case "read" => Some(Read)
    case "write" => Some(Write)
    case "admin" => Some(Admin)
    case _ => None
  }
  extension (s: Scope) {
    def asString: String = s match {
      case Read => "read"
      case Write => "write"
      case Admin => "admin"
    }
  }
}

final case class User(id: UUID,
                      sub: String,
                      name: String,
                      email: Option[String],
                      avatarUrl: Option[String],
                      isAdmin: Boolean,
                      disabled: Boolean,
                      timezone: String,
                      service: Boolean = false)
final case class Group(id: UUID, name: String)

/** 認証手段。 */
enum AuthVia {
  case Session

  /** 人の APIキー。scopes はキーのスコープ。 */
  case ApiKey(
    id: UUID,
    scopes: Set[Scope])
}

/**
 * 認証済みの利用者。isAdmin はシステム管理者（ADMIN_GROUPS の所属、または画面で管理者にしたユーザー）。
 * authTime は画面のセッションで、IdP（sruru）で本人が最後に認証した時刻（開発用のログインではログインの時刻. 分からなければ None）。
 */
final case class AuthSession(user: User,
                             groups: List[Group],
                             isAdmin: Boolean,
                             via: AuthVia = AuthVia.Session,
                             authTime: Option[Instant] = None) {

  /**
   * 値を表示してよいほど最近に本人が認証したか（画面のセッションだけを確かめる. window が 0 なら確かめない）.
   * API キーはブラウザの外（プログラム）から使うもので、再認証できないので対象にしない（スコープ・期限・失効で守る）.
   */
  def recentlyAuthenticated(now: Instant, window: java.time.Duration): Boolean = via match {
    case AuthVia.Session => window.isZero || authTime.exists(t => !t.plus(window).isBefore(now))
    case _: AuthVia.ApiKey => true
  }

  /** 更新系の操作ができるか（read スコープだけのキーは不可）。 */
  def canWrite: Boolean = via match {
    case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Write) || scopes.contains(Scope.Admin)
    case _ => true
  }

  /** 管理の操作に使える認証か（APIキーは admin スコープが必要. セッションは常に可）。 */
  def hasAdminScope: Boolean = via match {
    case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Admin)
    case _ => true
  }

  /** システム管理の操作ができるか（APIキーは admin スコープが必要）。 */
  def canAdmin: Boolean = isAdmin && hasAdminScope

  def viaString: String = via match {
    case AuthVia.Session => "web"
    case _: AuthVia.ApiKey => "api"
  }

  def isSession: Boolean = via == AuthVia.Session

  def scopeStrings: List[String] = via match {
    case AuthVia.ApiKey(_, s) => s.toList.map(_.asString).sorted
    case _ => List("read", "write") ++ Option.when(isAdmin)("admin")
  }
}

/** 金庫. dekEnc は親鍵で暗号化した金庫の鍵、kekId はその親鍵の指紋. */
final case class Vault(id: UUID, name: String, description: String, dekEnc: Array[Byte], kekId: String)

/** 親鍵で暗号化した金庫の鍵と、その親鍵の指紋（値を読み書きするときに、行をロックして読んだもの）. */
final case class VaultKey(dekEnc: Array[Byte], kekId: String)

/** 金庫のアクセストークン（サーバー・CI 用）. pathPrefix の下だけを扱える. */
final case class VaultToken(id: UUID, vaultId: UUID, name: String, pathPrefix: String, canWrite: Boolean) {
  def allows(path: String): Boolean = path.startsWith(pathPrefix)
}

/** API の呼び出し元: 人（セッション・人の API キー）か、金庫のアクセストークン. */
enum Caller {
  case Person(s: AuthSession)
  case Token(t: VaultToken)

  /** 監査ログの via. */
  def via: String = this match {
    case Person(s) => s.viaString
    case Token(_) => "token"
  }

  def userId: Option[UUID] = this match {
    case Person(s) => Some(s.user.id)
    case Token(_) => None
  }

  /** 版の作成者などに残す名前（人はユーザー名、トークンは「トークン: 名前」）. */
  def label: String = this match {
    case Person(s) => s.user.name
    case Token(t) => s"トークン: ${t.name}"
  }
}

package stoutouwai.core

import java.util.UUID

/** UUID として読めれば Some（読めなければ None）。 */
def uuidOpt(s: String): Option[UUID] = scala.util.Try(UUID.fromString(s.trim)).toOption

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

  /** サーバーの中の処理。 */
  case System(
    kind: String)
}

/** 認証済みの利用者。isAdmin はシステム管理者（ADMIN_GROUPS の所属、または画面で管理者にしたユーザー）。 */
final case class AuthSession(user: User, groups: List[Group], isAdmin: Boolean, via: AuthVia = AuthVia.Session) {

  /** 更新系の操作ができるか（read スコープだけのキーは不可）。 */
  def canWrite: Boolean = via match {
    case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Write) || scopes.contains(Scope.Admin)
    case _ => true
  }

  /** システム管理の操作ができるか（APIキーは admin スコープが必要）。 */
  def canAdmin: Boolean = isAdmin &&
    (via match {
      case AuthVia.ApiKey(_, scopes) => scopes.contains(Scope.Admin)
      case _ => true
    })

  def viaString: String = via match {
    case AuthVia.Session => "web"
    case _: AuthVia.ApiKey => "api"
    case AuthVia.System(k) => k
  }

  def isSession: Boolean = via == AuthVia.Session

  def scopeStrings: List[String] = via match {
    case AuthVia.ApiKey(_, s) => s.toList.map(_.asString).sorted
    case _ => List("read", "write") ++ Option.when(isAdmin)("admin")
  }
}

/** 金庫. dekEnc は親鍵で暗号化した金庫の鍵、kekId はその親鍵の指紋. */
final case class Vault(id: UUID, name: String, description: String, dekEnc: Array[Byte], kekId: String)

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

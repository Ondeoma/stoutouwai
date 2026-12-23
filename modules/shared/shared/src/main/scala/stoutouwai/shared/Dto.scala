package stoutouwai.shared

import io.circe.*

import java.util.UUID

// バックエンド(JVM)と画面(Scala.js)の両方で使う API の型。
// 日時は Timestamp（JVM では Instant）、日付は "yyyy-MM-dd" の文字列（Scala.js で java.time を使わないため）。

object ApiScope {
  val Read = "read"
  val Write = "write"
  val Admin = "admin"
  val all: List[String] = List(Read, Write, Admin)
}

// ------------------------------------------------------------------ ユーザー

final case class UserBrief(id: UUID, name: String, avatarUrl: Option[String], bot: Boolean = false)
  derives Encoder.AsObject, Decoder

final case class UserDto(id: UUID,
                         name: String,
                         email: Option[String],
                         avatarUrl: Option[String],
                         isAdmin: Boolean,
                         disabled: Boolean,
                         lastLoginAt: Option[Timestamp],
                         groups: List[String],
                         service: Boolean = false,
                         idpRevoked: Boolean = false) derives Encoder.AsObject, Decoder

final case class MeDto(id: UUID,
                       name: String,
                       email: Option[String],
                       avatarUrl: Option[String],
                       isAdmin: Boolean,
                       timezone: String,
                       via: String,
                       scopes: List[String],
                       appNames: Map[String, String] = Map.empty) derives Encoder.AsObject, Decoder

final case class UpdateUserReq(isAdmin: Option[Boolean], disabled: Option[Boolean]) derives Encoder.AsObject, Decoder

final case class ApiKeyDto(id: UUID,
                           name: String,
                           prefix: String,
                           scopes: List[String],
                           createdAt: Timestamp,
                           expiresAt: Option[Timestamp],
                           lastUsedAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

final case class CreateApiKeyReq(name: String, scopes: List[String], expiresInDays: Option[Int])
  derives Encoder.AsObject, Decoder

final case class CreateServiceAccountReq(name: String) derives Encoder.AsObject, Decoder

final case class CreatedApiKeyDto(key: String, info: ApiKeyDto) derives Encoder.AsObject, Decoder

final case class AuditDto(id: Long,
                          at: Timestamp,
                          actor: Option[UserBrief],
                          via: String,
                          action: String,
                          target: Option[String],
                          detail: Json) derives Encoder.AsObject, Decoder

/** 画面の初期設定. */
final case class ClientConfigDto(devLogin: Boolean, version: String) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ 金庫

/** 金庫での役割（弱い順）. */
object VaultRole {
  val Read = "read"
  val Write = "write"
  val Admin = "admin"
  val all: List[String] = List(Read, Write, Admin)

  def rank(r: String): Int = all.indexOf(r)

  /** 本人の役割とグループの役割のうち、いちばん強いもの. 役割が無ければ None（システム管理者も同じ）. */
  def effective(roles: List[String]): Option[String] =
    roles.filter(all.contains).maxByOption(rank)

  /** r が need 以上の強さか. */
  def atLeast(r: String, need: String): Boolean = rank(r) >= rank(need) && rank(need) >= 0

  def label(r: String): String = r match {
    case Read => "読み取り"
    case Write => "書き込み"
    case Admin => "管理"
    case x => x
  }
}

final case class VaultDto(id: UUID,
                          name: String,
                          description: String,
                          role: String,
                          secrets: Int,
                          createdAt: Timestamp,
                          updatedAt: Timestamp) derives Encoder.AsObject, Decoder

/** 管理画面の金庫（メンバーでないものも. 中身は返さない. admins: 使える「管理」の人の数. visible: 自分もメンバーか）. */
final case class AdminVaultDto(id: UUID,
                               name: String,
                               secrets: Int,
                               members: Int,
                               admins: Int,
                               visible: Boolean,
                               deletedAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

final case class CreateVaultReq(name: String, description: Option[String]) derives Encoder.AsObject, Decoder

final case class UpdateVaultReq(description: String) derives Encoder.AsObject, Decoder

/** 金庫のメンバー. user か group のどちらか一方. */
final case class MemberDto(user: Option[UserBrief], group: Option[String], role: String)
  derives Encoder.AsObject, Decoder

final case class MemberReq(userId: Option[UUID], group: Option[String], role: String) derives Encoder.AsObject, Decoder

final case class SetMembersReq(members: List[MemberReq]) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ シークレット

final case class SecretDto(path: String,
                           description: String,
                           version: Int,
                           updatedAt: Timestamp,
                           updatedBy: Option[String]) derives Encoder.AsObject, Decoder

final case class SecretValueDto(path: String, version: Int, value: String) derives Encoder.AsObject, Decoder

/** 値を作る指定. charset は alnum（英数字）・hex・base64url・symbols（英数字と記号）. */
final case class GenerateReq(length: Int = 32, charset: String = "alnum") derives Encoder.AsObject, Decoder

/** 作る・値を変える. value と generate のどちらも無ければ、説明だけを変える. */
final case class PutSecretReq(value: Option[String] = None,
                              generate: Option[GenerateReq] = None,
                              description: Option[String] = None) derives Encoder.AsObject, Decoder

final case class VersionDto(version: Int, createdAt: Timestamp, createdBy: Option[String], current: Boolean)
  derives Encoder.AsObject, Decoder

final case class RestoreReq(version: Int) derives Encoder.AsObject, Decoder

/** 消したシークレット（戻せる間のもの. 値は含まない）. purgeAt は完全に消える日時の目安. */
final case class DeletedSecretDto(id: UUID,
                                  path: String,
                                  description: String,
                                  version: Int,
                                  deletedAt: Timestamp,
                                  purgeAt: Timestamp) derives Encoder.AsObject, Decoder

/** 消した金庫（戻せる間のもの）. purgeAt は完全に消える日時の目安. */
final case class DeletedVaultDto(id: UUID,
                                 name: String,
                                 description: String,
                                 secrets: Int,
                                 deletedAt: Timestamp,
                                 purgeAt: Timestamp) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ アクセストークン

final case class VaultTokenDto(id: UUID,
                               name: String,
                               prefix: String,
                               pathPrefix: String,
                               canWrite: Boolean,
                               createdAt: Timestamp,
                               createdBy: Option[UserBrief],
                               expiresAt: Option[Timestamp],
                               lastUsedAt: Option[Timestamp]) derives Encoder.AsObject, Decoder

final case class CreateVaultTokenReq(name: String,
                                     pathPrefix: Option[String],
                                     canWrite: Boolean,
                                     expiresInDays: Option[Int])
  derives Encoder.AsObject, Decoder

final case class CreatedVaultTokenDto(token: String, info: VaultTokenDto) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ 名前の決まり（画面とサーバーで同じものを使う）

object Rules {
  private val VaultName = "^[a-z0-9][a-z0-9-]{0,62}$".r
  private val Segment = "^[A-Za-z0-9_.-]+$".r
  private val EnvName = "^[A-Za-z_][A-Za-z0-9_]*$".r

  val MaxPath = 200
  val MaxValueBytes: Int = 64 * 1024
  val MaxDescription = 1000

  /** 1 人が作れる金庫の数（消したものは数えない）. */
  val MaxVaultsPerUser = 100

  /** 1 つの金庫のシークレットの数. */
  val MaxSecretsPerVault = 1000

  /** 1 つのシークレットに残す版の数（これより古い版は、新しい版を書いたときに消す）. */
  val MaxVersions = 100

  /** 消した金庫・シークレットを残す日数（その間は戻せる. 漏れた値を早く消すため短めにする）. */
  val DeletedKeepDays = 7

  /** 個人の APIキーの有効期限の上限（日）. サービスアカウントのキーは 3650 日まで. */
  val MaxPersonalKeyDays = 365

  /** 金庫の名前: 英小文字・数字・ハイフン（先頭は英小文字か数字）、63 文字まで. */
  def vaultName(s: String): Boolean = VaultName.matches(s)

  /** シークレットのパス: 英数字と _ . - の区切りを / でつなぐ（. と .. だけの区切りは不可）、200 文字まで. */
  def secretPath(s: String): Boolean =
    s.nonEmpty && s.length <= MaxPath && s.split("/", -1).forall(p => Segment.matches(p) && p != "." && p != "..")

  /** パスの接頭辞: 空か、/ で終わるパス. */
  def pathPrefix(s: String): Boolean = s.isEmpty || (s.endsWith("/") && secretPath(s.dropRight(1)))

  def envName(s: String): Boolean = EnvName.matches(s)

  /** まとめて取り出すときの名前（接頭辞を除き、/ を _ にする）. */
  def envKey(path: String, prefix: String): String = path.stripPrefix(prefix).replace('/', '_')

  /** フォルダー（最後の / まで. 無ければ空）. */
  def folder(path: String): String = path.lastIndexOf('/') match {
    case -1 => ""
    case i => path.take(i + 1)
  }
}

/** 画面の URL. */
object Paths {
  def vault(name: String): String = s"/v/$name"
  def vaultSettings(name: String): String = s"/v/$name/settings"
}

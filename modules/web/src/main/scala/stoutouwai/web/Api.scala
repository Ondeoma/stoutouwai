package stoutouwai.web

import io.circe.*
import io.circe.syntax.*
import org.scalajs.dom
import sbirds.web.{ApiError, Dialog}
import stoutouwai.shared.*

import java.util.UUID
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

/** バックエンドの REST API（共通部分は sbirds-lib の ApiBase）. */
object Api extends sbirds.web.ApiBase {

  /**
   * 値の表示・コピーの前に再認証が要る（Reauth.Code の 403）ときは、確かめてから IdP（sruru）でログインし直させ、今の画面に戻る.
   * 呼び出し元には ApiError(401) を返す（Toasts は 401 を知らせないので、確認の画面だけを出す）.
   */
  override protected def failed(e: ApiError): Future[Nothing] =
    if (!e.code.contains(Reauth.Code)) super.failed(e)
    else {
      val back = here
      Dialog.confirm("値を見る・コピーするには、もう一度ログインして本人であることを確かめてください。", "ログインし直す", danger = false) {
        dom.window.location.href = reloginUrl(back)
      }
      Future.failed(ApiError(401, "もう一度ログインしてください"))
    }

  // ---------------------------------------------------------------- 認証・自分

  def clientConfig(): Future[ClientConfigDto] = get[ClientConfigDto]("/api/client-config")
  def me(): Future[MeDto] = get[MeDto]("/api/me")
  def devLogin(name: String, email: String, admin: Boolean, returnTo: String): Future[Json] =
    post[Json](
      "/auth/dev-login",
      Json.obj("name" -> name.asJson, "email" -> email.asJson, "admin" -> admin.asJson, "returnTo" -> returnTo.asJson)
    )

  /** ログアウトして、次に開く URL（IdP のログアウト画面か「/」）を返す. */
  def logout(): Future[String] = post[Json]("/auth/logout").map(_.hcursor.get[String]("redirect").getOrElse("/"))
  def users(q: String, limit: Int = 20): Future[List[UserBrief]] =
    get[List[UserBrief]]("/api/users" + query("q" -> Some(q), "limit" -> Some(limit.toString)))

  // ---------------------------------------------------------------- 金庫

  private def v(name: String): String = s"/api/vaults/${enc(name)}"

  /** パスの区切り（/）は残し、区切りの中だけをエンコードする. */
  private def p(path: String): String = path.split("/", -1).map(enc).mkString("/")

  def vaults(): Future[List[VaultDto]] = get[List[VaultDto]]("/api/vaults")
  def vault(name: String): Future[VaultDto] = get[VaultDto](v(name))
  def createVault(name: String, description: String): Future[VaultDto] =
    post[VaultDto]("/api/vaults", CreateVaultReq(name, Some(description)).asJson)
  def updateVault(name: String, description: String): Future[VaultDto] =
    patch[VaultDto](v(name), UpdateVaultReq(description).asJson)
  def deleteVault(name: String): Future[Unit] = delete(v(name) + query("confirm" -> Some(name)))
  def deletedVaults(): Future[List[DeletedVaultDto]] = get[List[DeletedVaultDto]]("/api/deleted-vaults")
  def undeleteVault(id: UUID): Future[VaultDto] = post[VaultDto](s"/api/deleted-vaults/$id/restore")

  // 管理画面（システム管理者）
  def adminVaults(): Future[List[AdminVaultDto]] = get[List[AdminVaultDto]]("/api/admin/vaults")
  def adminMembers(name: String): Future[List[MemberDto]] =
    get[List[MemberDto]](s"/api/admin/vaults/${enc(name)}/members")
  def adminSetMembers(name: String, ms: List[MemberReq]): Future[List[MemberDto]] =
    put[List[MemberDto]](s"/api/admin/vaults/${enc(name)}/members", SetMembersReq(ms).asJson)
  def adminUndelete(id: UUID): Future[Unit] = postUnit(s"/api/admin/deleted-vaults/$id/restore")

  def members(name: String): Future[List[MemberDto]] = get[List[MemberDto]](v(name) + "/members")
  def setMembers(name: String, ms: List[MemberReq]): Future[List[MemberDto]] =
    put[List[MemberDto]](v(name) + "/members", SetMembersReq(ms).asJson)

  def secrets(name: String): Future[List[SecretDto]] = get[List[SecretDto]](v(name) + "/secrets")
  def secret(name: String, path: String, version: Option[Int] = None): Future[SecretValueDto] =
    get[SecretValueDto](v(name) + "/secrets/" + p(path) + query("version" -> version.map(_.toString)))
  def putSecret(name: String, path: String, r: PutSecretReq): Future[SecretDto] =
    put[SecretDto](v(name) + "/secrets/" + p(path), r.asJson.dropNullValues)
  def deleteSecret(name: String, path: String): Future[Unit] = delete(v(name) + "/secrets/" + p(path))
  def versions(name: String, path: String): Future[List[VersionDto]] =
    get[List[VersionDto]](v(name) + "/versions/" + p(path))
  def deleteVersion(name: String, path: String, version: Int): Future[Unit] =
    delete(v(name) + "/versions/" + p(path) + query("version" -> Some(version.toString)))
  def deletedSecrets(name: String): Future[List[DeletedSecretDto]] =
    get[List[DeletedSecretDto]](v(name) + "/deleted-secrets")
  def undeleteSecret(name: String, id: UUID): Future[SecretDto] =
    post[SecretDto](v(name) + s"/deleted-secrets/$id/restore")
  def rotateKey(name: String): Future[Json] = post[Json](v(name) + "/rotate-key")
  def restore(name: String, path: String, version: Int): Future[SecretDto] =
    post[SecretDto](v(name) + "/restore/" + p(path), RestoreReq(version).asJson)

  def tokens(name: String): Future[List[VaultTokenDto]] = get[List[VaultTokenDto]](v(name) + "/tokens")
  def createToken(name: String, r: CreateVaultTokenReq): Future[CreatedVaultTokenDto] =
    post[CreatedVaultTokenDto](v(name) + "/tokens", r.asJson)
  def revokeToken(name: String, id: UUID): Future[Unit] = delete(v(name) + s"/tokens/$id")
  def vaultAudit(name: String): Future[List[AuditDto]] = get[List[AuditDto]](v(name) + "/audit?limit=200")
}

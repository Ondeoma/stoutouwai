package stoutouwai.core

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.{Base64, UUID}
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

/**
 * 鍵束: 親鍵（KEK）で金庫の鍵（DEK）を、DEK でシークレットの値を、AES-256-GCM で暗号化する.
 * 暗号文の形: [形式の番号 1 バイト][IV 12 バイト][暗号文＋タグ 16 バイト].
 * AAD に「何の暗号文か」（金庫の ID・シークレットの ID と版）を入れ、別の行に写しても復号できないようにする.
 *
 * current は今の親鍵、previous は入れ替える前の親鍵（復号だけに使う）. どちらも 32 バイト.
 */
final class Keyring(current: Array[Byte], previous: List[Array[Byte]]) {
  require(current.length == 32 && previous.forall(_.length == 32), "親鍵は32バイトにしてください")

  /** 今の親鍵の指紋（DB の kek_id）. */
  val currentId: String = Keyring.fingerprint(current)

  private val byId: Map[String, Array[Byte]] =
    (previous.map(k => Keyring.fingerprint(k) -> k) :+ (currentId -> current)).toMap

  /** 新しい金庫の鍵を作り、今の親鍵で暗号化したものを返す. */
  def newDek(vaultId: UUID): Array[Byte] = wrap(vaultId, Keyring.random(32))

  def wrap(vaultId: UUID, dek: Array[Byte]): Array[Byte] = Keyring.seal(current, dek, Keyring.dekAad(vaultId))

  /** 金庫の鍵を取り出す. 親鍵が無い・壊れているなら None. */
  def unwrap(vaultId: UUID, kekId: String, enc: Array[Byte]): Option[Array[Byte]] =
    byId.get(kekId).flatMap(k => Keyring.open(k, enc, Keyring.dekAad(vaultId)))

  /** 前の親鍵で暗号化した金庫の鍵を、今の親鍵で暗号化し直す（入れ替えの途中）. 今の親鍵のものなら None. */
  def rewrap(vaultId: UUID, kekId: String, enc: Array[Byte]): Option[Array[Byte]] =
    if kekId == currentId then None else unwrap(vaultId, kekId, enc).map(wrap(vaultId, _))

  def knows(kekId: String): Boolean = byId.contains(kekId)

  /** 金庫の鍵を取り出す（行をロックして読んだ VaultKey から）. */
  def unwrap(vaultId: UUID, k: VaultKey): Option[Array[Byte]] = unwrap(vaultId, k.kekId, k.dekEnc)

  /**
   * 金庫の鍵（DEK）を作り直す: 新しい DEK（今の親鍵で暗号化したもの）と、値を前の DEK で復号して新しい DEK で暗号化し直す関数.
   * 親鍵が漏れたとき、その親鍵で取り出せる前の DEK を使えなくするために使う. 前の DEK を取り出せなければ None.
   */
  def rotateDek(vaultId: UUID, cur: VaultKey): Option[(VaultKey, (UUID, Int, Array[Byte]) => Option[Array[Byte]])] =
    unwrap(vaultId, cur).map { old =>
      val fresh = Keyring.random(32)
      val reseal = (secretId: UUID, version: Int, enc: Array[Byte]) => {
        val aad = Keyring.valueAad(secretId, version)
        Keyring.open(old, enc, aad).map(Keyring.seal(fresh, _, aad))
      }
      VaultKey(wrap(vaultId, fresh), currentId) -> reseal
    }
}

object Keyring {
  private val rnd = new SecureRandom()
  private val Format: Byte = 1

  /** 開発用（DEV_LOGIN）の固定の親鍵. 本番では使わない. */
  val DevKey: Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest("stoutouwai-development-master-key".getBytes(UTF_8))

  /** base64（標準・URL 用のどちらでも）の 32 バイトの鍵を読む. */
  def parseKey(s: String): Either[String, Array[Byte]] = {
    val t = s.trim
    scala.util.Try(Base64.getDecoder.decode(t)).orElse(scala.util.Try(Base64.getUrlDecoder.decode(t))).toOption match {
      case Some(b) if b.length == 32 => Right(b)
      case Some(b) => Left(s"32バイトの鍵を base64 で指定してください（いまは ${b.length} バイト）")
      case None => Left("base64 として読めません")
    }
  }

  def fingerprint(key: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(key).take(8).map(b => f"${b & 0xff}%02x").mkString

  def random(n: Int): Array[Byte] = {
    val a = new Array[Byte](n)
    rnd.nextBytes(a)
    a
  }

  private def dekAad(vaultId: UUID): Array[Byte] = s"stoutouwai:dek:$vaultId".getBytes(UTF_8)

  def valueAad(secretId: UUID, version: Int): Array[Byte] = s"stoutouwai:value:$secretId:$version".getBytes(UTF_8)

  def seal(key: Array[Byte], plain: Array[Byte], aad: Array[Byte]): Array[Byte] = {
    val iv = random(12)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv))
    c.updateAAD(aad)
    Array(Format) ++ iv ++ c.doFinal(plain)
  }

  def open(key: Array[Byte], enc: Array[Byte], aad: Array[Byte]): Option[Array[Byte]] =
    if enc.length < 1 + 12 + 16 || enc(0) != Format then None
    else
      scala.util.Try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, enc.slice(1, 13)))
        c.updateAAD(aad)
        c.doFinal(enc.drop(13))
      }.toOption

  /** 値を金庫の鍵で暗号化する. */
  def sealValue(dek: Array[Byte], secretId: UUID, version: Int, value: String): Array[Byte] =
    seal(dek, value.getBytes(UTF_8), valueAad(secretId, version))

  def openValue(dek: Array[Byte], secretId: UUID, version: Int, enc: Array[Byte]): Option[String] =
    open(dek, enc, valueAad(secretId, version)).map(new String(_, UTF_8))
}

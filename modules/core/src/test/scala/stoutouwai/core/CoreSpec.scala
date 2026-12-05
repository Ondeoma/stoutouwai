package stoutouwai.core

import munit.FunSuite
import stoutouwai.shared.{GenerateReq, Rules}

import java.util.UUID

/** 鍵束・値の作成・まとめての書き出し・名前の決まり. */
class CoreSpec extends FunSuite {

  private def key(n: Int): Array[Byte] = Array.fill(32)(n.toByte)

  test("鍵束: 値は金庫の鍵で暗号化し、別のシークレット・別の版としては復号できない") {
    val kr = new Keyring(key(1), Nil)
    val vault = UUID.randomUUID()
    val dekEnc = kr.newDek(vault)
    val dek = kr.unwrap(vault, kr.currentId, dekEnc).get
    val s = UUID.randomUUID()
    val enc = Keyring.sealValue(dek, s, 3, "パスワード")
    assertEquals(Keyring.openValue(dek, s, 3, enc), Some("パスワード"))
    assertEquals(Keyring.openValue(dek, s, 2, enc), None)
    assertEquals(Keyring.openValue(dek, UUID.randomUUID(), 3, enc), None)
    // 別の金庫の鍵としても取り出せない
    assertEquals(kr.unwrap(UUID.randomUUID(), kr.currentId, dekEnc), None)
    // 同じ値でも、暗号文は毎回変わる
    assert(!Keyring.sealValue(dek, s, 3, "パスワード").sameElements(enc))
  }

  test("鍵束: 親鍵を入れ替えると、前の親鍵の金庫の鍵を今の親鍵で暗号化し直せる") {
    val old = new Keyring(key(1), Nil)
    val vault = UUID.randomUUID()
    val dekEnc = old.newDek(vault)
    val dek = old.unwrap(vault, old.currentId, dekEnc).get
    val next = new Keyring(key(2), List(key(1)))
    assertNotEquals(next.currentId, old.currentId)
    assertEquals(next.unwrap(vault, old.currentId, dekEnc).map(_.toList), Some(dek.toList))
    val re = next.rewrap(vault, old.currentId, dekEnc).get
    assertEquals(next.unwrap(vault, next.currentId, re).map(_.toList), Some(dek.toList))
    assertEquals(next.rewrap(vault, next.currentId, re), None) // 今の親鍵のものはそのまま
    // 前の親鍵を外すと、古いものは開けない
    assertEquals(new Keyring(key(2), Nil).unwrap(vault, old.currentId, dekEnc), None)
  }

  test("鍵束: 親鍵は base64 の32バイト") {
    val b64 = java.util.Base64.getEncoder.encodeToString(key(7))
    assertEquals(Keyring.parseKey(b64).map(_.toList), Right(key(7).toList))
    assert(Keyring.parseKey("c2hvcnQ=").isLeft)
    assert(Keyring.parseKey("!!").isLeft)
  }

  test("値を作る: 長さと文字の種類") {
    assertEquals(Secrets.generate(GenerateReq(40, "hex")).map(_.length), Some(40))
    assert(Secrets.generate(GenerateReq(40, "hex")).get.forall("0123456789abcdef".contains(_)))
    assert(Secrets.generate(GenerateReq(64, "symbols")).get.forall(c =>
      c.isLetterOrDigit || "!#%+,-.:=@^_~".contains(c)
    ))
    assertEquals(Secrets.generate(GenerateReq(4, "alnum")), None)
    assertEquals(Secrets.generate(GenerateReq(32, "emoji")), None)
  }

  test("役割: いちばん強いもの. システム管理者は管理") {
    assertEquals(Secrets.effectiveRole(List("read", "write"), isAdmin = false), Some("write"))
    assertEquals(Secrets.effectiveRole(Nil, isAdmin = false), None)
    assertEquals(Secrets.effectiveRole(Nil, isAdmin = true), Some("admin"))
  }

  test("まとめて書き出す: 接頭辞を除いて / を _ に. 名前にできないもの・重なるものはエラー") {
    val es = Secrets.envEntries("prod/", List("prod/db/PASSWORD" -> "a'b", "prod/APP_SECRET" -> "x\ny"))
    assertEquals(es, Right(List("APP_SECRET" -> "x\ny", "db_PASSWORD" -> "a'b")))
    assertEquals(Secrets.dotenv(es.toOption.get), "APP_SECRET='x\ny'\ndb_PASSWORD=\"a'b\"\n")
    // ' と " の両方を含むときは、シェルの書き方にする
    assertEquals(Secrets.dotenv(List("A" -> "a'\"b")), "A='a'\\''\"b'\n")
    // systemd: どの値もダブルクォートで、\ " ` $ を \ で逃がす
    assertEquals(Secrets.systemd(List("A" -> "a'\"b$c`d\\e\nf")), "A=\"a'\\\"b\\$c\\`d\\\\e\nf\"\n")
    assertEquals(Secrets.shell(List("A" -> "1")), "export A='1'\n")
    assertEquals(Secrets.envEntries("", List("prod/x-y" -> "1")), Left(ErrorCode.EnvNameInvalid))
    assertEquals(Secrets.envEntries("", List("a/B" -> "1", "a_B" -> "2")), Left(ErrorCode.EnvNameDuplicated))
  }

  test("名前の決まり: 金庫の名前・パス・接頭辞") {
    assert(Rules.vaultName("skea") && Rules.vaultName("infra-2") && !Rules.vaultName("-x") && !Rules.vaultName("Skea"))
    assert(Rules.secretPath("prod/APP_SECRET") && Rules.secretPath("a.b/c-d_e"))
    assert(!Rules.secretPath("") && !Rules.secretPath("/a") && !Rules.secretPath("a/") && !Rules.secretPath("a//b"))
    assert(!Rules.secretPath("a/../b") && !Rules.secretPath("a b") && !Rules.secretPath("x" * 201))
    assert(Rules.pathPrefix("") && Rules.pathPrefix("prod/") && !Rules.pathPrefix("prod") && !Rules.pathPrefix("/"))
    assertEquals(Rules.folder("prod/db/PASSWORD"), "prod/db/")
    assertEquals(Rules.folder("TOP"), "")
  }
}

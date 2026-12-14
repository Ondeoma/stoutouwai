package stoutouwai.core

import munit.FunSuite
import stoutouwai.shared.{GenerateReq, Rules, VaultRole}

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
    assertEquals(VaultRole.effective(List("read", "write"), isAdmin = false), Some("write"))
    assertEquals(VaultRole.effective(Nil, isAdmin = false), None)
    assertEquals(VaultRole.effective(Nil, isAdmin = true), Some("admin"))
  }

  test("まとめて書き出す: 接頭辞を除いて / を _ に. 名前にできないもの・重なるものはエラー") {
    val es = Secrets.envEntries("prod/", List("prod/db/PASSWORD" -> "a'b", "prod/APP_SECRET" -> "x\ny"))
    assertEquals(es, Right(List("APP_SECRET" -> "x\ny", "db_PASSWORD" -> "a'b")))
    // dotenv はいつもシングルクォート（' は '\'' にする）
    assertEquals(Secrets.dotenv(es.toOption.get), "APP_SECRET='x\ny'\ndb_PASSWORD='a'\\''b'\n")
    assertEquals(Secrets.dotenv(List("A" -> "a'\"b")), "A='a'\\''\"b'\n")
    // ' と ` を含んでも、ダブルクォートにはしない（source したときにコマンドが動かない）
    assertEquals(Secrets.dotenv(List("A" -> "it's `id`")), "A='it'\\''s `id`'\n")
    // systemd: どの値もダブルクォートで、\ " ` $ を \ で逃がす
    assertEquals(Secrets.systemd(List("A" -> "a'\"b$c`d\\e\nf")), "A=\"a'\\\"b\\$c\\`d\\\\e\nf\"\n")
    assertEquals(Secrets.shell(List("A" -> "1")), "export A='1'\n")
    assertEquals(Secrets.envEntries("", List("prod/x-y" -> "1")), Left(ErrorCode.EnvNameInvalid))
    assertEquals(Secrets.envEntries("", List("a/B" -> "1", "a_B" -> "2")), Left(ErrorCode.EnvNameDuplicated))
  }

  /** 危ない文字を含む値. シェルで読んで、そのままの値に戻るか・コマンドが動かないかを確かめる. */
  private val tricky = List(
    "it's `touch PWNED`",
    "$(touch PWNED)",
    "a'b\"c$HOME`x`\\d",
    "'; touch PWNED; '",
    "line1\nline2\n",
    "cr\r\nlf",
    "tab\there  space ",
    "!history !! ${x:-y}",
    "'",
    "''",
    "\\",
    "",
    "日本語の値"
  )

  test("dotenv・shell: シェルで読むと、どの値もそのままの値になり、コマンドは動かない") {
    val sh = List("/bin/sh", "/bin/bash").find(p => java.nio.file.Files.isExecutable(java.nio.file.Paths.get(p)))
    assume(sh.isDefined, "シェルがない")
    val dir = java.nio.file.Files.createTempDirectory("stoutouwai-env")
    try {
      val entries = tricky.zipWithIndex.map((v, i) => s"V$i" -> v)
      def roundTrip(text: String, load: String): Unit = {
        val file = dir.resolve("vars")
        java.nio.file.Files.writeString(file, text)
        // 1 つずつ NUL で区切って出す（改行を含む値も比べられるように）
        val script = s"$load; " + entries.map((k, _) => s"printf '%s\\0' \"$$$k\"").mkString("; ")
        val p = new ProcessBuilder(sh.get, "-c", script).directory(dir.toFile).redirectErrorStream(false).start()
        val out = new String(p.getInputStream.readAllBytes(), "UTF-8")
        assertEquals(p.waitFor(), 0)
        assertEquals(out.split("\u0000", -1).toList.dropRight(1), entries.map(_._2))
        assert(!java.nio.file.Files.exists(dir.resolve("PWNED")), "値の中のコマンドが動いた")
      }
      roundTrip(Secrets.dotenv(entries), "set -a; . ./vars; set +a")
      roundTrip(Secrets.shell(entries), ". ./vars")
    } finally {
      java.nio.file.Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(java.nio.file.Files.delete)
    }
  }

  test("まとめて取り出す形式: 名前で選び、json だけ application/json") {
    assertEquals(EnvFormat.parse("systemd"), Some(EnvFormat.Systemd))
    assertEquals(EnvFormat.parse("yaml"), None)
    assert(EnvFormat.Json.json && !EnvFormat.Dotenv.json)
    assertEquals(EnvFormat.Json.render(List("A" -> "a\"b")), "{\"A\":\"a\\\"b\"}")
  }

  test("鍵束: 金庫の鍵を作り直すと、値は新しい鍵でだけ読め、前の鍵では読めない") {
    val kr = new Keyring(key(1), Nil)
    val vault = UUID.randomUUID()
    val cur = VaultKey(kr.newDek(vault), kr.currentId)
    val old = kr.unwrap(vault, cur).get
    val s = UUID.randomUUID()
    val enc = Keyring.sealValue(old, s, 1, "値")
    val (next, reseal) = kr.rotateDek(vault, cur).get
    val fresh = kr.unwrap(vault, next).get
    assert(!fresh.sameElements(old))
    val re = reseal(s, 1, enc).get
    assertEquals(Keyring.openValue(fresh, s, 1, re), Some("値"))
    assertEquals(Keyring.openValue(old, s, 1, re), None)
    // 別の版としては暗号化し直せない（AAD が合わない）
    assertEquals(reseal(s, 2, enc), None)
    // 知らない親鍵の金庫の鍵は作り直せない
    assertEquals(new Keyring(key(9), Nil).rotateDek(vault, cur), None)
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

  test("値の表示の前の再認証: 画面のセッションは本人の認証から決めた時間以内だけ. API キーは求めない") {
    val now = java.time.Instant.parse("2026-12-14T00:00:00Z")
    val window = java.time.Duration.ofMinutes(15)
    val u = User(UUID.randomUUID(), "s", "名前", None, None, false, false, "Asia/Tokyo")
    def at(min: Long) = AuthSession(u, Nil, false, authTime = Some(now.minusSeconds(min * 60)))
    assert(at(14).recentlyAuthenticated(now, window))
    assert(at(15).recentlyAuthenticated(now, window))
    assert(!at(16).recentlyAuthenticated(now, window))
    assert(!AuthSession(u, Nil, false).recentlyAuthenticated(now, window), "認証の時刻が分からなければ求める")
    assert(at(60).recentlyAuthenticated(now, java.time.Duration.ZERO), "0 なら求めない")
    assert(AuthSession(u, Nil, false, AuthVia.ApiKey(UUID.randomUUID(), Set(Scope.Read))).recentlyAuthenticated(
      now,
      window
    ))
  }
}

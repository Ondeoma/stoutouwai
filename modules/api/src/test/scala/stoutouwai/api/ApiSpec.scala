package stoutouwai.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import sbirds.auth.Crypto
import stoutouwai.core.{Keyring, User}
import stoutouwai.db.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.Duration

/** REST API を、ルートを通して確かめる（DB が要る）。 */
class ApiSpec extends DbSuite {

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "https://stoutouwai.example.com")

  private final case class Env(app: HttpApp[IO], users: UserStore, activity: ActivityStore, sess: SessionAuth)

  private def env(xa: doobie.Transactor[IO], keys: Keyring = new Keyring(Keyring.DevKey, Nil)): Env = {
    val users = new UserStore(xa); val vaults = new VaultStore(xa); val activity = new ActivityStore(xa)
    val sess = new SessionAuth(users, vaults, cfg)
    val svc = new VaultService(vaults, activity, keys)
    val rest = new UserRoutes(users, activity, sbirds.auth.IdpDirectory.none, sess).routes <+>
      new VaultRoutes(svc, sess).routes <+>
      new SecretRoutes(svc, sess).routes
    Env(Guards(rest, cfg).orNotFound, users, activity, sess)
  }

  private def key(e: Env, u: User, scopes: List[String] = List("read", "write", "admin")): IO[String] = {
    val (k, prefix) = ApiKeys.generate()
    e.users.createKey(u.id, "test", prefix, Crypto.sha256(k), scopes, None).as(k)
  }

  /** 呼び出して、状態と本文（JSON として読めなければ文字列）を返す. */
  private def call(e: Env, method: Method, path: String, key: String, body: Option[Json] = None): IO[(Status, Json)] = {
    val r0 = Request[IO](method, Uri.unsafeFromString(path))
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, key)))
    e.app.run(body.fold(r0)(r0.withEntity(_))).flatMap(r =>
      r.bodyText.compile.string.map(s => r.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
    )
  }

  /** Cookie のセッション（画面）で呼ぶ. */
  private def web(e: Env,
                  method: Method,
                  path: String,
                  ck: ResponseCookie,
                  body: Option[Json] = None,
                  extra: List[(String, String)] = Nil): IO[(Status, Json)] = {
    val r0 = extra.foldLeft(
      Request[IO](method, Uri.unsafeFromString(path)).addCookie(cfg.cookieName, ck.content)
        .putHeaders("Origin" -> cfg.publicUrl)
    )((r, h) => r.putHeaders(h))
    e.app.run(body.fold(r0)(r0.withEntity(_))).flatMap(r =>
      r.bodyText.compile.string.map(s => r.status -> io.circe.parser.parse(s).getOrElse(Json.fromString(s)))
    )
  }

  private def str(j: Json, f: String): String = j.hcursor.get[String](f).getOrElse(fail(s"$f がありません: ${j.noSpaces}"))

  private def vaultName = s"t-${UUID.randomUUID().toString.take(8)}"

  withDb("金庫を作り、シークレットを書く・読む・版を戻す・まとめて取り出す・消す") { xa =>
    val e = env(xa)
    val v = vaultName
    for {
      u <- newUser(e.users, "持ち主")
      k <- key(e, u)
      created <-
        call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson, "description" -> "説明".asJson)))
      dup <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson)))
      bad <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> "Bad Name".asJson)))
      p1 <-
        call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/DB_PASSWORD", k, Some(Json.obj("value" -> "hunter2".asJson)))
      p2 <-
        call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/DB_PASSWORD", k, Some(Json.obj("value" -> "s3cret'x".asJson)))
      gen <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/secrets/prod/APP_SECRET",
        k,
        Some(Json.obj("generate" -> Json.obj("length" -> 40.asJson, "charset" -> "hex".asJson)))
      )
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/dev/ONLY_DEV", k, Some(Json.obj("value" -> "d".asJson)))
      list <- call(e, Method.GET, s"/api/vaults/$v/secrets?prefix=prod/", k)
      cur <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/DB_PASSWORD", k)
      old <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/DB_PASSWORD?version=1", k)
      vs <- call(e, Method.GET, s"/api/vaults/$v/versions/prod/DB_PASSWORD", k)
      back <- call(e, Method.POST, s"/api/vaults/$v/restore/prod/DB_PASSWORD", k, Some(Json.obj("version" -> 1.asJson)))
      afterBack <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/DB_PASSWORD", k)
      dotenv <- call(e, Method.GET, s"/api/vaults/$v/env?prefix=prod/", k)
      json <- call(e, Method.GET, s"/api/vaults/$v/env?prefix=prod/&format=json", k)
      desc <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/secrets/prod/APP_SECRET",
        k,
        Some(Json.obj("description" -> "署名の鍵".asJson))
      )
      noValue <- call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/NEW", k, Some(Json.obj("description" -> "x".asJson)))
      del <- call(e, Method.DELETE, s"/api/vaults/$v/secrets/dev/ONLY_DEV", k)
      gone <- call(e, Method.GET, s"/api/vaults/$v/secrets/dev/ONLY_DEV", k)
      audit <- call(e, Method.GET, s"/api/vaults/$v/audit", k)
      vaults <- call(e, Method.GET, "/api/vaults", k)
    } yield {
      assertEquals(created._1, Status.Created)
      assertEquals((str(created._2, "role"), str(created._2, "description")), ("admin", "説明"))
      assertEquals(dup._1, Status.Conflict)
      assertEquals(bad._1, Status.BadRequest)
      assertEquals((p1._1, p2._1, gen._1), (Status.Ok, Status.Ok, Status.Ok))
      assertEquals(p2._2.hcursor.get[Int]("version"), Right(2))
      // 一覧に値は入らない
      assertEquals(list._2.asArray.get.map(j => str(j, "path")).toList, List("prod/APP_SECRET", "prod/DB_PASSWORD"))
      assert(!list._2.noSpaces.contains("hunter2"))
      assertEquals(str(cur._2, "value"), "s3cret'x")
      assertEquals(str(old._2, "value"), "hunter2")
      assertEquals(vs._2.asArray.get.map(_.hcursor.get[Int]("version").toOption.get).toList, List(2, 1))
      assertEquals(back._2.hcursor.get[Int]("version"), Right(3))
      assertEquals(str(afterBack._2, "value"), "hunter2")
      val generated = json._2.hcursor.get[String]("APP_SECRET").toOption.get
      assert(generated.length == 40 && generated.forall("0123456789abcdef".contains(_)), generated)
      assertEquals(json._2.hcursor.get[String]("DB_PASSWORD"), Right("hunter2"))
      assertEquals(dotenv._2.asString.get, s"APP_SECRET='$generated'\nDB_PASSWORD='hunter2'\n")
      assertEquals((desc._1, str(desc._2, "description")), (Status.Ok, "署名の鍵"))
      assertEquals(noValue._1, Status.BadRequest)
      assertEquals((del._1, gone._1), (Status.NoContent, Status.NotFound))
      // 監査ログには取り出したことを残すが、値は残さない
      val actions = audit._2.asArray.get.map(j => str(j, "action")).toList
      assert(
        actions.contains("secret.read") && actions.contains("secret.export") && actions.contains("vault.create"),
        actions
      )
      assert(!audit._2.noSpaces.contains("hunter2") && !audit._2.noSpaces.contains(generated))
      assertEquals(
        vaults._2.asArray.get.filter(j => str(j, "name") == v).map(_.hcursor.get[Int]("secrets")).toList,
        List(Right(2))
      )
    }
  }

  withDb("権限: メンバーでなければ金庫は見えない。読み取り・書き込み・管理の役割と、APIキーのスコープ") { xa =>
    val e = env(xa)
    val v = vaultName
    for {
      a <- newUser(e.users, "管理する人")
      b <- newUser(e.users, "あとから入る人")
      ka <- key(e, a)
      kb <- key(e, b)
      kbRead <- key(e, b, List("read"))
      _ <- call(e, Method.POST, "/api/vaults", ka, Some(Json.obj("name" -> v.asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/KEY", ka, Some(Json.obj("value" -> "v".asJson)))
      hidden <- call(e, Method.GET, s"/api/vaults/$v/secrets/KEY", kb)
      listB0 <- call(e, Method.GET, "/api/vaults", kb)
      lastAdmin <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/members",
        ka,
        Some(Json.obj("members" -> Json.arr(Json.obj("group" -> "devs".asJson, "role" -> "admin".asJson))))
      )
      setRead <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/members",
        ka,
        Some(Json.obj("members" -> Json.arr(
          Json.obj("userId" -> a.id.asJson, "role" -> "admin".asJson),
          Json.obj("userId" -> b.id.asJson, "role" -> "read".asJson)
        )))
      )
      readOk <- call(e, Method.GET, s"/api/vaults/$v/secrets/KEY", kb)
      writeNg <- call(e, Method.PUT, s"/api/vaults/$v/secrets/KEY", kb, Some(Json.obj("value" -> "x".asJson)))
      tokensNg <- call(e, Method.GET, s"/api/vaults/$v/tokens", kb)
      _ <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/members",
        ka,
        Some(Json.obj("members" -> Json.arr(
          Json.obj("userId" -> a.id.asJson, "role" -> "admin".asJson),
          Json.obj("userId" -> b.id.asJson, "role" -> "write".asJson)
        )))
      )
      writeOk <- call(e, Method.PUT, s"/api/vaults/$v/secrets/KEY", kb, Some(Json.obj("value" -> "x".asJson)))
      scopeNg <- call(e, Method.PUT, s"/api/vaults/$v/secrets/KEY", kbRead, Some(Json.obj("value" -> "y".asJson)))
      delNoConfirm <- call(e, Method.DELETE, s"/api/vaults/$v", ka)
      delOk <- call(e, Method.DELETE, s"/api/vaults/$v?confirm=$v", ka)
      afterDel <- call(e, Method.GET, s"/api/vaults/$v/secrets/KEY", ka)
    } yield {
      assertEquals(hidden._1, Status.NotFound)
      assert(!listB0._2.noSpaces.contains(v))
      assertEquals(lastAdmin._1, Status.BadRequest)
      assertEquals(setRead._1, Status.Ok)
      assertEquals((readOk._1, str(readOk._2, "value")), (Status.Ok, "v"))
      assertEquals(writeNg._1, Status.Forbidden)
      assertEquals(tokensNg._1, Status.Forbidden)
      assertEquals(writeOk._1, Status.Ok)
      assertEquals(scopeNg._1, Status.Forbidden)
      assertEquals((delNoConfirm._1, delOk._1, afterDel._1), (Status.BadRequest, Status.NoContent, Status.NotFound))
    }
  }

  withDb("アクセストークン: 接頭辞の下だけ・読み取りだけ・ほかの金庫は見えない・失効したら使えない") { xa =>
    val e = env(xa)
    val v = vaultName
    val other = vaultName
    for {
      u <- newUser(e.users, "トークンを作る人")
      k <- key(e, u)
      ck <- e.sess.issue(u, None, Instant.now())
      _ <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson)))
      _ <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> other.asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/A", k, Some(Json.obj("value" -> "pa".asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/dev/A", k, Some(Json.obj("value" -> "da".asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$other/secrets/prod/A", k, Some(Json.obj("value" -> "oa".asJson)))
      badPrefix <- web(
        e,
        Method.POST,
        s"/api/vaults/$v/tokens",
        ck,
        Some(Json.obj("name" -> "x".asJson, "pathPrefix" -> "prod".asJson, "canWrite" -> false.asJson))
      )
      // 漏れた APIキーから、キーを失効させても残るトークンを作らせない（発行は画面のセッションだけ）
      byKey <- call(
        e,
        Method.POST,
        s"/api/vaults/$v/tokens",
        k,
        Some(Json.obj("name" -> "ci".asJson, "pathPrefix" -> "prod/".asJson, "canWrite" -> false.asJson))
      )
      made <- web(
        e,
        Method.POST,
        s"/api/vaults/$v/tokens",
        ck,
        Some(Json.obj("name" -> "ci".asJson, "pathPrefix" -> "prod/".asJson, "canWrite" -> false.asJson))
      )
      t = str(made._2, "token")
      tid = made._2.hcursor.downField("info").get[String]("id").toOption.get
      read <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", t)
      devNg <- call(e, Method.GET, s"/api/vaults/$v/secrets/dev/A", t)
      list <- call(e, Method.GET, s"/api/vaults/$v/secrets", t)
      envOk <- call(e, Method.GET, s"/api/vaults/$v/env?prefix=prod/&format=shell", t)
      envNg <- call(e, Method.GET, s"/api/vaults/$v/env", t)
      writeNg <- call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/A", t, Some(Json.obj("value" -> "x".asJson)))
      otherNg <- call(e, Method.GET, s"/api/vaults/$other/secrets/prod/A", t)
      membersNg <- call(e, Method.GET, s"/api/vaults/$v/members", t)
      tokens <- call(e, Method.GET, s"/api/vaults/$v/tokens", k)
      _ <- call(e, Method.DELETE, s"/api/vaults/$v/tokens/$tid", k)
      revoked <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", t)
      audit <- call(e, Method.GET, s"/api/vaults/$v/audit", k)
    } yield {
      assertEquals(badPrefix._1, Status.BadRequest)
      assertEquals(byKey._1, Status.Forbidden)
      assertEquals(made._1, Status.Created)
      assert(t.startsWith("stoutouwai_vt_"))
      assertEquals(str(read._2, "value"), "pa")
      assertEquals(devNg._1, Status.Forbidden)
      assertEquals(list._2.asArray.get.map(j => str(j, "path")).toList, List("prod/A"))
      assertEquals(envOk._2.asString, Some("export A='pa'\n"))
      assertEquals(envNg._1, Status.Forbidden)
      assertEquals(writeNg._1, Status.Forbidden)
      assertEquals(otherNg._1, Status.NotFound)
      assertEquals(membersNg._1, Status.Unauthorized)
      assert(!tokens._2.noSpaces.contains(t), "一覧にトークンの値は出さない")
      assertEquals(revoked._1, Status.Unauthorized)
      val log = audit._2.asArray.get
      assert(log.exists(j => str(j, "via") == "token" && str(j, "action") == "secret.read"))
      // 断った操作（接頭辞の外・書き込み・管理）も残る
      val denied = log.filter(j => str(j, "action") == "access.denied")
      assert(denied.exists(j => j.hcursor.get[String]("target") == Right("dev/A")), denied.toString)
      assert(denied.size >= 3, denied.toString)
      // まとめて取り出したときは、取り出したパスも残る（値は残さない）
      val exported = log.find(j => str(j, "action") == "secret.export").get
      assertEquals(exported.hcursor.downField("detail").get[List[String]]("paths"), Right(List("prod/A")))
    }
  }

  withDb("親鍵の入れ替え: 前の親鍵で作った金庫の値を、新しい親鍵で読め、鍵は暗号化し直される") { xa =>
    val old = new Keyring(Array.fill(32)(3.toByte), Nil)
    val next = new Keyring(Array.fill(32)(4.toByte), List(Array.fill(32)(3.toByte)))
    val v = vaultName
    for {
      e1 <- IO.pure(env(xa, old))
      u <- newUser(e1.users, "鍵を替える人")
      k <- key(e1, u)
      _ <- call(e1, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson)))
      _ <- call(e1, Method.PUT, s"/api/vaults/$v/secrets/A", k, Some(Json.obj("value" -> "before".asJson)))
      e2 = env(xa, next)
      readBefore <- call(e2, Method.GET, s"/api/vaults/$v/secrets/A", k)
      _ <- new VaultService(new VaultStore(xa), e2.activity, next).rewrapAll
      vault <- new VaultStore(xa).findVault(v)
      onlyNew <- call(env(xa, new Keyring(Array.fill(32)(4.toByte), Nil)), Method.GET, s"/api/vaults/$v/secrets/A", k)
      onlyOld <- call(env(xa, old), Method.GET, s"/api/vaults/$v/secrets/A", k)
      // 親鍵が漏れたときに備え、金庫の鍵（DEK）そのものを作り直す. 前の DEK では読めなくなる
      e3 = env(xa, new Keyring(Array.fill(32)(4.toByte), Nil))
      ck <- e3.sess.issue(u, None, Instant.now())
      _ <- call(e3, Method.PUT, s"/api/vaults/$v/secrets/A", k, Some(Json.obj("value" -> "after".asJson)))
      rotateByKey <- call(e3, Method.POST, s"/api/vaults/$v/rotate-key", k)
      rotated <- web(e3, Method.POST, s"/api/vaults/$v/rotate-key", ck)
      vault2 <- new VaultStore(xa).findVault(v)
      cur <- call(e3, Method.GET, s"/api/vaults/$v/secrets/A", k)
      v1 <- call(e3, Method.GET, s"/api/vaults/$v/secrets/A?version=1", k)
      found <- new VaultStore(xa).findSecret(vault2.get.id, "A")
      enc <- new VaultStore(xa).versionValue(vault2.get.id, found.get._1, 2)
    } yield {
      assertEquals(str(readBefore._2, "value"), "before")
      assertEquals(vault.map(_.kekId), Some(next.currentId))
      assertEquals(str(onlyNew._2, "value"), "before")
      assertEquals(onlyOld._1, Status.InternalServerError)
      assertEquals(rotateByKey._1, Status.Forbidden)
      assertEquals((rotated._1, rotated._2.hcursor.get[Int]("versions")), (Status.Ok, Right(2)))
      assertEquals((str(cur._2, "value"), str(v1._2, "value")), ("after", "before"))
      val oldDek = next.unwrap(vault.get.id, vault.get.kekId, vault.get.dekEnc).get
      assertEquals(Keyring.openValue(oldDek, found.get._1, 2, enc.get._2), None)
      assert(!vault2.get.dekEnc.sameElements(vault.get.dekEnc))
    }
  }

  withDb("APIキーの発行: 名前は100文字まで、有効期限は3650日まで（大きすぎる日数で落ちない）") { xa =>
    val e = env(xa)
    for {
      u <- newUser(e.users, "鍵の人")
      ck <- e.sess.issue(u, None, Instant.now())
      post = (body: Json) =>
        e.app.run(Request[IO](Method.POST, Uri.unsafeFromString("/api/me/api-keys"))
          .addCookie(cfg.cookieName, ck.content).putHeaders("Origin" -> cfg.publicUrl).withEntity(body)).map(_.status)
      long <- post(Json.obj("name" -> ("あ" * 101).asJson, "scopes" -> List("read").asJson))
      huge <- post(Json.obj(
        "name" -> "長すぎる期限".asJson,
        "scopes" -> List("read").asJson,
        "expiresInDays" -> Int.MaxValue.asJson
      ))
      good <- post(Json.obj("name" -> "ふつう".asJson, "scopes" -> List("read").asJson, "expiresInDays" -> 365.asJson))
      // 個人のキーは 365 日まで. 無期限（0・省略）は 90 日になる
      tooLong <- post(Json.obj("name" -> "長い".asJson, "scopes" -> List("read").asJson, "expiresInDays" -> 366.asJson))
      noLimit <- post(Json.obj("name" -> "無期限".asJson, "scopes" -> List("read").asJson, "expiresInDays" -> 0.asJson))
      keys <- e.users.keys(u.id)
      // admin スコープはだれでも付けられる（金庫の管理に使う）. システム管理者の API は、システム管理者でなければ使えない
      adminScope <- post(Json.obj("name" -> "金庫の管理".asJson, "scopes" -> List("read", "admin").asJson))
      k <- key(e, u)
      sys <- call(e, Method.GET, "/api/admin/users", k)
    } yield {
      assertEquals(
        List(long, huge, good, adminScope, tooLong, noLimit),
        List(Status.BadRequest, Status.BadRequest, Status.Created, Status.Created, Status.BadRequest, Status.Created)
      )
      assert(keys.forall(_.expiresAt.isDefined), keys.toString)
      assertEquals(sys._1, Status.Forbidden)
    }
  }

  withDb("サービスアカウント: 画面のシステム管理者だけが作ってキーを発行でき、キーで金庫を扱える") { xa =>
    val e = env(xa)
    val v = vaultName
    for {
      adm <- newUser(e.users, "システム管理者")
      _ <- e.users.update(adm.id, Some(true), None)
      adm2 <- e.users.find(adm.id).map(_.get)
      plain <- newUser(e.users, "ふつうの人")
      ckAdm <- e.sess.issue(adm2, None, Instant.now())
      ckPlain <- e.sess.issue(plain, None, Instant.now())
      post = (ck: org.http4s.ResponseCookie, path: String, body: Json) =>
        e.app.run(Request[IO](Method.POST, Uri.unsafeFromString(path))
          .addCookie(cfg.cookieName, ck.content).putHeaders("Origin" -> cfg.publicUrl).withEntity(body))
          .flatMap(r => r.as[Json].map(r.status -> _))
      byPlain <- post(ckPlain, "/api/admin/service-accounts", Json.obj("name" -> "配置".asJson))
      admKey <- key(e, adm2)
      byKey <- call(e, Method.POST, "/api/admin/service-accounts", admKey, Some(Json.obj("name" -> "配置".asJson)))
      created <- post(ckAdm, "/api/admin/service-accounts", Json.obj("name" -> "配置".asJson))
      saId = str(created._2, "id")
      keyReq = Json.obj("name" -> "本番".asJson, "scopes" -> List("read", "write").asJson, "expiresInDays" -> 30.asJson)
      forHuman <- post(ckAdm, s"/api/admin/users/${plain.id}/api-keys", keyReq)
      issued <- post(ckAdm, s"/api/admin/users/$saId/api-keys", keyReq)
      saKey = str(issued._2, "key")
      listed <- call(e, Method.GET, s"/api/admin/users/$saId/api-keys", admKey)
      mkVault <- call(e, Method.POST, "/api/vaults", saKey, Some(Json.obj("name" -> v.asJson)))
      put <- call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/A", saKey, Some(Json.obj("value" -> "a\"$b".asJson)))
      envR <- e.app.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/vaults/$v/env?prefix=prod/&format=systemd"))
        .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, saKey)))).flatMap(_.bodyText.compile.string)
      sys <- call(e, Method.GET, "/api/admin/users", saKey)
    } yield {
      assertEquals(byPlain._1, Status.Forbidden)
      assertEquals(byKey._1, Status.Forbidden)
      assertEquals(created._1, Status.Created)
      assertEquals(created._2.hcursor.get[Boolean]("bot"), Right(true))
      assertEquals(forHuman._1, Status.BadRequest)
      assertEquals(issued._1, Status.Created)
      assertEquals(listed._2.asArray.map(_.size), Some(1))
      assertEquals(List(mkVault._1, put._1), List(Status.Created, Status.Ok))
      assertEquals(envR, "A=\"a\\\"\\$b\"\n")
      assertEquals(sys._1, Status.Forbidden)
    }
  }

  withDb("読めない本文の応答に値を出さない. 同じパスへの同時の作成は、版を1つずつ進める") { xa =>
    val e = env(xa)
    val v = vaultName
    for {
      u <- newUser(e.users, "持ち主")
      k <- key(e, u)
      _ <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson)))
      bad <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/secrets/X",
        k,
        Some(Json.obj("value" -> "TOP-SECRET-VALUE".asJson, "description" -> 1.asJson))
      )
      puts <- (1 to 6).toList.parTraverse(i =>
        call(e, Method.PUT, s"/api/vaults/$v/secrets/RACE", k, Some(Json.obj("value" -> s"v$i".asJson)))
      )
      list <- call(e, Method.GET, s"/api/vaults/$v/versions/RACE", k)
    } yield {
      assertEquals(bad._1, Status.BadRequest)
      assert(!bad._2.noSpaces.contains("TOP-SECRET"), bad._2.noSpaces)
      assert(bad._2.noSpaces.contains("description"), bad._2.noSpaces)
      assert(puts.forall(_._1 == Status.Ok), puts.map(_._1).toString)
      assertEquals(puts.flatMap(_._2.hcursor.get[Int]("version").toOption).sorted, (1 to 6).toList)
      assertEquals(list._2.asArray.map(_.size), Some(6))
    }
  }

  withDb("Authorization があれば、有効なキーでない限り Cookie のセッションに落ちない") { xa =>
    val e = env(xa)
    for {
      u <- newUser(e.users, "両方送る人")
      ck <- e.sess.issue(u, None, Instant.now())
      cookieOnly <- web(e, Method.GET, "/api/me", ck)
      junk <- web(e, Method.GET, "/api/me", ck, extra = List("Authorization" -> "Bearer stoutouwai_vt_xxxxxxxx"))
      basic <- web(e, Method.GET, "/api/me", ck, extra = List("Authorization" -> "Basic dTpw"))
      // 更新の要求も、Origin を確かめずに Cookie で通ることはない
      post <- web(
        e,
        Method.POST,
        "/api/vaults",
        ck,
        Some(Json.obj("name" -> "x-auth".asJson)),
        List("Authorization" -> "Bearer nope", "Origin" -> "https://evil.example")
      )
    } yield {
      assertEquals(cookieOnly._1, Status.Ok)
      assertEquals(junk._1, Status.Unauthorized)
      assertEquals(basic._1, Status.Unauthorized)
      assertEquals(post._1, Status.Unauthorized)
    }
  }

  withDb("前の版を消す: 金庫の管理の役割の人だけ. 今の版は消せない") { xa =>
    val e = env(xa)
    val v = vaultName
    for {
      a <- newUser(e.users, "管理する人")
      b <- newUser(e.users, "書く人")
      ka <- key(e, a)
      kb <- key(e, b)
      _ <- call(e, Method.POST, "/api/vaults", ka, Some(Json.obj("name" -> v.asJson)))
      _ <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/members",
        ka,
        Some(Json.obj("members" -> Json.arr(
          Json.obj("userId" -> a.id.asJson, "role" -> "admin".asJson),
          Json.obj("userId" -> b.id.asJson, "role" -> "write".asJson)
        )))
      )
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ka, Some(Json.obj("value" -> "leaked".asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ka, Some(Json.obj("value" -> "new".asJson)))
      byWriter <- call(e, Method.DELETE, s"/api/vaults/$v/versions/K?version=1", kb)
      current <- call(e, Method.DELETE, s"/api/vaults/$v/versions/K?version=2", ka)
      ok <- call(e, Method.DELETE, s"/api/vaults/$v/versions/K?version=1", ka)
      gone <- call(e, Method.GET, s"/api/vaults/$v/secrets/K?version=1", ka)
      cur <- call(e, Method.GET, s"/api/vaults/$v/secrets/K", ka)
    } yield {
      assertEquals(byWriter._1, Status.Forbidden)
      assertEquals(current._1, Status.BadRequest)
      assertEquals(ok._1, Status.NoContent)
      assertEquals(gone._1, Status.NotFound)
      assertEquals(str(cur._2, "value"), "new")
    }
  }

  withDb("システム管理者にも、メンバーでない金庫は見えない. 管理画面の API（画面のセッション）でメンバーを変えられる") { xa =>
    val e = env(xa)
    val v = vaultName
    def names(j: Json): List[String] = j.asArray.toList.flatten.map(str(_, "name"))
    for {
      o <- newUser(e.users, "持ち主"); ko <- key(e, o)
      a <- newUser(e.users, "管理者"); _ <- e.users.update(a.id, Some(true), None)
      ka <- key(e, a); ck <- e.sess.issue(a, None, java.time.Instant.now())
      _ <- call(e, Method.POST, "/api/vaults", ko, Some(Json.obj("name" -> v.asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ko, Some(Json.obj("value" -> "himitsu".asJson)))
      list <- call(e, Method.GET, "/api/vaults", ka)
      hidden <- List("", "/members", "/secrets", "/secrets/K", "/env", "/audit")
        .traverse(p => call(e, Method.GET, s"/api/vaults/$v$p", ka).map(_._1))
      denied <- List("/api/admin/vaults", s"/api/admin/vaults/$v/members")
        .traverse(call(e, Method.GET, _, ko).map(_._1))
      all <- call(e, Method.GET, "/api/admin/vaults", ka)
      path = s"/api/admin/vaults/$v/members"
      ms = Some(Json.obj("members" -> Json.arr(
        Json.obj("userId" -> o.id.asJson, "role" -> "admin".asJson),
        Json.obj("userId" -> a.id.asJson, "role" -> "read".asJson)
      )))
      byKey <- call(e, Method.PUT, path, ka, ms)
      noAdmin <- web(e, Method.PUT, path, ck, Some(Json.obj("members" -> Json.arr())))
      ok <- web(e, Method.PUT, path, ck, ms)
      seen <- call(e, Method.GET, s"/api/vaults/$v/secrets/K", ka)
      audit <- call(e, Method.GET, s"/api/vaults/$v/audit", ko)
      _ <- call(e, Method.DELETE, s"/api/vaults/$v?confirm=$v", ko)
      gone <- call(e, Method.GET, "/api/admin/vaults", ka)
      vid = gone._2.asArray.toList.flatten.find(j => str(j, "name") == v).map(str(_, "id")).getOrElse(fail("ない"))
      back <- web(e, Method.POST, s"/api/admin/deleted-vaults/$vid/restore", ck)
      again <- call(e, Method.GET, s"/api/vaults/$v", ko)
    } yield {
      assert(!names(list._2).contains(v))
      assertEquals(hidden.distinct, List(Status.NotFound))
      assertEquals(denied.distinct, List(Status.Forbidden))
      assert(names(all._2).contains(v) && !all._2.noSpaces.contains("himitsu"))
      assertEquals((byKey._1, noAdmin._1, ok._1), (Status.Forbidden, Status.BadRequest, Status.Ok))
      assertEquals(str(seen._2, "value"), "himitsu")
      assert(audit._2.asArray.toList.flatten.exists(str(_, "action") == "admin.vault.members"))
      assertEquals((back._1, again._1), (Status.NoContent, Status.Ok))
    }
  }

  withDb("消したものを戻す: シークレットも金庫も管理の役割の人だけ. 同じ名前があれば断り、監査ログに残す") { xa =>
    val e = env(xa)
    val v = vaultName
    def id(j: Json): String = j.asArray.flatMap(_.headOption).map(str(_, "id")).getOrElse(fail(s"空です: ${j.noSpaces}"))
    def names(j: Json): List[String] = j.asArray.toList.flatten.map(str(_, "name"))
    for {
      a <- newUser(e.users, "管理する人")
      b <- newUser(e.users, "書く人")
      ka <- key(e, a)
      kb <- key(e, b)
      kaWrite <- key(e, a, List("read", "write"))
      _ <- call(e, Method.POST, "/api/vaults", ka, Some(Json.obj("name" -> v.asJson)))
      _ <- call(
        e,
        Method.PUT,
        s"/api/vaults/$v/members",
        ka,
        Some(Json.obj("members" -> Json.arr(
          Json.obj("userId" -> a.id.asJson, "role" -> "admin".asJson),
          Json.obj("userId" -> b.id.asJson, "role" -> "write".asJson)
        )))
      )
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ka, Some(Json.obj("value" -> "v1".asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ka, Some(Json.obj("value" -> "v2".asJson)))
      _ <- call(e, Method.DELETE, s"/api/vaults/$v/secrets/K", kb)
      listByWriter <- call(e, Method.GET, s"/api/vaults/$v/deleted-secrets", kb)
      listByScope <- call(e, Method.GET, s"/api/vaults/$v/deleted-secrets", kaWrite)
      list <- call(e, Method.GET, s"/api/vaults/$v/deleted-secrets", ka)
      sid = id(list._2)
      byWriter <- call(e, Method.POST, s"/api/vaults/$v/deleted-secrets/$sid/restore", kb)
      // 同じパスで作り直していれば戻せない
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/K", ka, Some(Json.obj("value" -> "other".asJson)))
      taken <- call(e, Method.POST, s"/api/vaults/$v/deleted-secrets/$sid/restore", ka)
      _ <- call(e, Method.DELETE, s"/api/vaults/$v/secrets/K", ka)
      ok <- call(e, Method.POST, s"/api/vaults/$v/deleted-secrets/$sid/restore", ka)
      again <- call(e, Method.POST, s"/api/vaults/$v/deleted-secrets/$sid/restore", ka)
      value <- call(e, Method.GET, s"/api/vaults/$v/secrets/K", ka)
      old <- call(e, Method.GET, s"/api/vaults/$v/secrets/K?version=1", ka)
      after <- call(e, Method.GET, s"/api/vaults/$v/deleted-secrets", ka)
      // 金庫
      _ <- call(e, Method.DELETE, s"/api/vaults/$v?confirm=$v", ka)
      vaultsA <- call(e, Method.GET, "/api/deleted-vaults", ka)
      vaultsB <- call(e, Method.GET, "/api/deleted-vaults", kb)
      vid = vaultsA._2.asArray.toList.flatten.find(j => str(j, "name") == v).map(str(_, "id")).getOrElse(fail("ない"))
      vByWriter <- call(e, Method.POST, s"/api/deleted-vaults/$vid/restore", kb)
      vByScope <- call(e, Method.POST, s"/api/deleted-vaults/$vid/restore", kaWrite)
      _ <- call(e, Method.POST, "/api/vaults", kb, Some(Json.obj("name" -> v.asJson)))
      vTaken <- call(e, Method.POST, s"/api/deleted-vaults/$vid/restore", ka)
      _ <- call(e, Method.DELETE, s"/api/vaults/$v?confirm=$v", kb)
      vOk <- call(e, Method.POST, s"/api/deleted-vaults/$vid/restore", ka)
      vValue <- call(e, Method.GET, s"/api/vaults/$v/secrets/K", kb)
      audit <- call(e, Method.GET, s"/api/vaults/$v/audit", ka)
    } yield {
      assertEquals((listByWriter._1, listByScope._1), (Status.Forbidden, Status.Forbidden))
      assertEquals(list._2.asArray.map(_.map(str(_, "path")).toList), Some(List("K")))
      assertEquals(list._2.asArray.flatMap(_.headOption).flatMap(_.hcursor.get[Int]("version").toOption), Some(2))
      assertEquals(byWriter._1, Status.Forbidden)
      assertEquals((taken._1, str(taken._2, "code")), (Status.Conflict, "STOUTOUWAI-3015"))
      assertEquals((ok._1, str(ok._2, "path")), (Status.Ok, "K"))
      assertEquals(again._1, Status.NotFound)
      assertEquals((str(value._2, "value"), str(old._2, "value")), ("v2", "v1"))
      // 戻したものは一覧から消え、後で消した同じパスのものは残る
      assertEquals(after._2.asArray.map(_.size), Some(1))
      assert(after._2.noSpaces.contains("\"K\"") && !after._2.noSpaces.contains(sid))
      assert(names(vaultsA._2).contains(v))
      assert(!names(vaultsB._2).contains(v))
      assertEquals((vByWriter._1, vByScope._1), (Status.Forbidden, Status.Forbidden))
      assertEquals((vTaken._1, str(vTaken._2, "code")), (Status.Conflict, "STOUTOUWAI-2012"))
      assertEquals((vOk._1, str(vOk._2, "name")), (Status.Ok, v))
      assertEquals(str(vValue._2, "value"), "v2")
      val actions = audit._2.asArray.toList.flatten.map(str(_, "action"))
      assert(actions.contains("secret.undelete") && actions.contains("vault.undelete"), actions)
    }
  }

  withDb("IdP で止める: セッションを消し、API キーを断る. 何度呼んでも同じで、戻すとキーはそのまま使える") { xa =>
    import doobie.implicits.*
    import doobie.postgres.implicits.*
    val e = env(xa)
    val h = new IdpUserEvents(e.users)
    for {
      u <- newUser(e.users, "IdP で外す人")
      k <- key(e, u)
      ck <- e.sess.issue(u, None, Instant.now())
      before <- (call(e, Method.GET, "/api/me", k), web(e, Method.GET, "/api/me", ck)).tupled
      mark = sql"select idp_revoked_at from app_user where id = ${u.id}".query[Option[java.time.Instant]].unique
      _ <- h.revoked(u.sub, "disabled")
      first <- mark.transact(xa)
      // 2 回目（送り直し・照らし合わせ）でも同じ結果. 時刻は最初のまま
      _ <- h.revoked(u.sub, "access_removed")
      second <- mark.transact(xa)
      sessions <- sql"select count(*) from session where user_id = ${u.id}".query[Int].unique.transact(xa)
      during <- (call(e, Method.GET, "/api/me", k), web(e, Method.GET, "/api/me", ck)).tupled
      // 管理の画面で「IdP で停止中」と分かり、候補（無効を除く一覧）には出ない
      all <- e.users.list(Some("IdP で外す人"), includeDisabled = true)
      candidates <- e.users.list(Some("IdP で外す人"), includeDisabled = false)
      _ <- h.restored(u.sub) *> h.restored(u.sub)
      after <- (call(e, Method.GET, "/api/me", k), web(e, Method.GET, "/api/me", ck)).tupled
      // 知らない sub は何もしない
      _ <- h.revoked("sruru:nobody", "deleted") *> h.restored("sruru:nobody")
    } yield {
      assertEquals((before._1._1, before._2._1), (Status.Ok, Status.Ok))
      assert(first.isDefined && first == second)
      assertEquals(sessions, 0)
      assertEquals((during._1._1, during._2._1), (Status.Unauthorized, Status.Unauthorized))
      assert(all.exists(x => x.id == u.id && x.idpRevoked && !x.disabled))
      assert(!candidates.exists(_.id == u.id))
      // キーはそのまま使える. 消したセッションは戻らない
      assertEquals((after._1._1, after._2._1), (Status.Ok, Status.Unauthorized))
    }
  }

  withDb("IdP で戻しても管理者の無効は残り、ログインに成功すると IdP で止めた印が外れる") { xa =>
    import doobie.implicits.*
    import doobie.postgres.implicits.*
    val e = env(xa)
    val h = new IdpUserEvents(e.users)
    for {
      a <- newUser(e.users, "管理者が無効にした人")
      _ <- e.users.update(a.id, None, Some(true))
      _ <- h.revoked(a.sub, "disabled") *> h.restored(a.sub)
      a2 <- e.users.find(a.id)
      b <- newUser(e.users, "ログインで戻る人")
      _ <- h.revoked(b.sub, "consent_revoked")
      b2 <- e.users.upsert(b.sub, b.name, b.email, None)
      mark <- sql"select idp_revoked_at, idp_revoked_reason from app_user where id = ${b.id}"
        .query[(Option[java.time.Instant], Option[String])].unique.transact(xa)
    } yield {
      assert(a2.exists(_.disabled), "IdP で戻すと管理者の無効まで外れます")
      assert(b2.exists(!_.disabled))
      assertEquals(mark, (None, None))
    }
  }

  test("IdP の知らせの受け口: OIDC を使うときだけ /auth/user-events をつなぎ、偽の JWT は 401") {
    val oidcCfg =
      sbirds.auth.OidcConfig("https://sruru.example.com", "stoutouwai", "secret", s"${cfg.publicUrl}/auth/callback")
    val handler = new sbirds.auth.UserEventHandler {
      def revoked(sub: String, reason: String) = IO.raiseError(new RuntimeException("呼ばれないはず"))
      def restored(sub: String) = IO.raiseError(new RuntimeException("呼ばれないはず"))
    }
    val req = Request[IO](Method.POST, Uri.unsafeFromString("/auth/user-events"))
      .withEntity(UrlForm("user_update_token" -> "not-a-jwt"))
    for {
      oidc <- sbirds.auth.OidcClient.create(oidcCfg, org.http4s.client.Client.fromHttpApp(HttpApp.notFound[IO]))
      on <- Guards(sbirds.http.UserEventRoutes.optional(Some(oidc), handler), cfg).orNotFound.run(req)
      off <- Guards(sbirds.http.UserEventRoutes.optional(None, handler), cfg).orNotFound.run(req)
    } yield assertEquals((on.status, off.status), (Status.Unauthorized, Status.NotFound))
  }

  /** 署名を確かめない読み取り用の JWT（header.payload.署名）. */
  private def fakeJwt(claims: Json): String = {
    def b64(j: Json) = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(j.noSpaces.getBytes("UTF-8"))
    s"${b64(Json.obj("alg" -> "RS256".asJson))}.${b64(claims)}.c2lnbmF0dXJl"
  }

  private val idClaims = Json.obj(
    "iss" -> "https://sruru.example.com".asJson,
    "aud" -> "stoutouwai".asJson,
    "sub" -> "u-1".asJson,
    "email" -> "secret-mail@example.com".asJson,
    "nonce" -> "n-1".asJson,
    "sbirds_apps" -> Json.obj("stui" -> "ストゥイ".asJson),
    "sbirds_app" -> "金庫".asJson
  )

  withDb("セッション: ID トークンそのものは持たず、要る項目だけを持つ. 前の版が持った ID トークンでもアプリの一覧を読める") { xa =>
    val e = env(xa)
    val jwt = fakeJwt(idClaims)
    val claims = sbirds.auth.LoginResult(sbirds.auth.Identity("u-1", None, "名前", Nil), jwt).sessionClaims
    def names(c: String) =
      e.sess.appNames(Request[IO](Method.GET, uri"/api/me").addCookie(cfg.cookieName, c))
    for {
      u <- newUser(e.users, "セッションの人")
      ck <- e.sess.issue(u, Some(claims), Instant.now())
      stored <- e.users.sessionClaims(Crypto.sha256(ck.content))
      n <- names(ck.content)
      // 前の版（V5 の前）は ID トークンそのものを持っていた
      old = Crypto.randomToken()
      _ <- e.users.createSession(Crypto.sha256(old), u.id, Instant.now().plusSeconds(60), Some(jwt), None)
      oldNames <- names(old)
      _ <- e.sess.revoke(Request[IO](Method.POST, uri"/auth/logout").addCookie(cfg.cookieName, ck.content))
      gone <- e.users.sessionClaims(Crypto.sha256(ck.content))
    } yield {
      val s = stored.getOrElse(fail("要る項目が保存されていません"))
      assert(!s.contains(jwt.split('.')(2)) && !s.contains("secret-mail") && !s.contains("nonce"), s)
      assertEquals(n.get("stui"), Some("ストゥイ"))
      assertEquals(n.get(sbirds.auth.AppNames.SsoSubject), Some("u-1"))
      assertEquals(oldNames.get("stui"), Some("ストゥイ"))
      assertEquals(gone, None)
    }
  }

  withDb("値の表示の前の再認証: 画面のセッションは本人の認証が古ければ 403（コード付き）. API キー・アクセストークンは求めない") { xa =>
    val e = env(xa)
    val v = vaultName
    val reauth = stoutouwai.shared.Reauth.Code
    def code(j: Json) = j.hcursor.get[String]("code").toOption
    for {
      u <- newUser(e.users, "再認証の人")
      k <- key(e, u)
      _ <- call(e, Method.POST, "/api/vaults", k, Some(Json.obj("name" -> v.asJson)))
      _ <- call(e, Method.PUT, s"/api/vaults/$v/secrets/prod/A", k, Some(Json.obj("value" -> "va".asJson)))
      fresh <- e.sess.issue(u, None, Instant.now().minusSeconds(60))
      stale <- e.sess.issue(u, None, Instant.now().minusSeconds(16 * 60))
      // V5 の前のセッション（auth_time が分からない）
      unknown = Crypto.randomToken()
      _ <- e.users.createSession(Crypto.sha256(unknown), u.id, Instant.now().plusSeconds(60), None, None)
      freshRead <- web(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", fresh)
      staleRead <- web(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", stale)
      staleOld <- web(e, Method.GET, s"/api/vaults/$v/secrets/prod/A?version=1", stale)
      staleEnv <- web(e, Method.GET, s"/api/vaults/$v/env?prefix=prod/", stale)
      unknownRead <- web(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", ResponseCookie(cfg.cookieName, unknown))
      // 値を返さない操作は、そのまま使える
      staleList <- web(e, Method.GET, s"/api/vaults/$v/secrets", stale)
      staleWrite <- web(e, Method.PUT, s"/api/vaults/$v/secrets/prod/A", stale, Some(Json.obj("value" -> "vb".asJson)))
      keyRead <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", k)
      made <- web(
        e,
        Method.POST,
        s"/api/vaults/$v/tokens",
        fresh,
        Some(Json.obj("name" -> "ci".asJson, "pathPrefix" -> "prod/".asJson, "canWrite" -> false.asJson))
      )
      tokenRead <- call(e, Method.GET, s"/api/vaults/$v/secrets/prod/A", str(made._2, "token"))
      // 0 分にすると求めない
      offRead <- {
        val vaults = new VaultStore(xa)
        val off = new SessionAuth(e.users, vaults, cfg.copy(reauthWindow = Duration.Zero))
        val svc = new VaultService(vaults, e.activity, new Keyring(Keyring.DevKey, Nil))
        Guards(new SecretRoutes(svc, off).routes, cfg).orNotFound.run(
          Request[IO](Method.GET, Uri.unsafeFromString(s"/api/vaults/$v/secrets/prod/A"))
            .addCookie(cfg.cookieName, stale.content).putHeaders("Origin" -> cfg.publicUrl)
        ).map(_.status)
      }
    } yield {
      assertEquals(str(freshRead._2, "value"), "va")
      assertEquals((staleRead._1, code(staleRead._2)), (Status.Forbidden, Some(reauth)))
      assertEquals((staleOld._1, staleEnv._1, unknownRead._1), (Status.Forbidden, Status.Forbidden, Status.Forbidden))
      assertEquals((staleList._1, staleWrite._1), (Status.Ok, Status.Ok))
      assertEquals(str(keyRead._2, "value"), "vb")
      assertEquals(str(tokenRead._2, "value"), "vb")
      assertEquals(offRead, Status.Ok)
    }
  }

  test("再認証のログイン: prompt=login のときだけ IdP に max_age=0 も渡す") {
    assertEquals(
      sbirds.http.OidcLoginFlow.withMaxAge(List("prompt" -> "login")),
      List("prompt" -> "login", "max_age" -> "0")
    )
    assertEquals(
      sbirds.http.OidcLoginFlow.withMaxAge(List("prompt" -> "select_account")),
      List("prompt" -> "select_account")
    )
    assertEquals(sbirds.http.OidcLoginFlow.withMaxAge(Nil), Nil)
  }

  withDb("値の変更の知らせで、名前・メールアドレス・画像をログインを待たずに合わせる") { xa =>
    val users = new UserStore(xa)
    newUser(users, "名前を変える人").flatMap(u => sbirds.testkit.IdpUpdatedCheck(xa, new IdpUserEvents(users), u.sub))
  }
}

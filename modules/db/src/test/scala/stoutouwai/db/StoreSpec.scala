package stoutouwai.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import munit.CatsEffectSuite
import stoutouwai.core.*

import java.util.UUID

/** DB を使うテストの共通部分。TEST_DATABASE_URL がなければ飛ばす（例: jdbc:postgresql://localhost:54465/stoutouwai_test）。 */
trait DbSuite extends CatsEffectSuite {

  private val cfg: Option[DbConfig] = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "stoutouwai"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "stoutouwai")
    )
  )

  private val xaFixture = ResourceSuiteLocalFixture(
    "xa",
    cfg.fold(Resource.eval(IO.raiseError[doobie.Transactor[IO]](new RuntimeException("no db"))))(c =>
      Resource.eval(Database.migrate(c)) *> Database.transactor(c)
    )
  )

  override def munitFixtures = if cfg.isDefined then List(xaFixture) else Nil

  protected def withDb(name: String)(body: doobie.Transactor[IO] => IO[Unit]): Unit =
    test(name) {
      if cfg.isEmpty then IO(assume(false, "TEST_DATABASE_URL が未設定")) else body(xaFixture())
    }

  protected def newUser(users: UserStore, name: String, avatar: Option[String] = None): IO[User] =
    users.upsert(s"test:${UUID.randomUUID()}", name, Some(s"${UUID.randomUUID()}@example.com"), avatar).map(_.get)
}

class StoreSpec extends DbSuite {

  withDb("ユーザー: IdP のアイコンを写し、外されたら外す") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    for {
      a <- users.upsert(sub, "山田", None, Some("https://idp.example/avatars/1.png")).map(_.get)
      _ = assertEquals(a.avatarUrl, Some("https://idp.example/avatars/1.png"))
      b <- users.upsert(sub, "山田 太郎", None, Some("https://idp.example/avatars/2.png")).map(_.get)
      _ = assertEquals((b.id, b.name, b.avatarUrl), (a.id, "山田 太郎", Some("https://idp.example/avatars/2.png")))
      c <- users.upsert(sub, "山田 太郎", None, None).map(_.get)
      _ = assertEquals(c.avatarUrl, None)
    } yield ()
  }

  withDb("IdP の利用者を先に登録すると候補に出て、ログインしたときに同じ利用者になる") { xa =>
    val users = new UserStore(xa)
    val sub = s"test:${UUID.randomUUID()}"
    val name = s"先に登録${UUID.randomUUID().toString.take(8)}"
    for {
      _ <- users.preRegister(sub, name, Some("pre@example.com"))
      _ <- users.preRegister(sub, "別の名前", None) // すでにあれば何もしない
      found <- users.list(Some(name), includeDisabled = false)
      _ = assertEquals(found.map(u => (u.name, u.email, u.service)), List((name, Some("pre@example.com"), false)))
      u <- users.upsert(sub, name, Some("pre@example.com"), None).map(_.get)
      _ = assertEquals(u.id, found.head.id)
    } yield ()
  }

  withDb("サービスアカウント: 同じ sub ではログインできない") { xa =>
    val users = new UserStore(xa)
    for {
      sa <- users.createService("配置の作業")
      _ = assert(sa.service && sa.sub.startsWith("service:"))
      r <- users.upsert(sa.sub, "なりすまし", None, None)
      _ = assertEquals(r, None)
      after <- users.find(sa.id)
      _ = assertEquals(after.map(_.name), Some("配置の作業"))
      listed <- users.list(None, includeDisabled = true, 2000)
      _ = assert(listed.find(_.id == sa.id).exists(_.service))
    } yield ()
  }

  private def vault(store: VaultStore, owner: User): IO[Vault] = {
    val id = UUID.randomUUID()
    val v = Vault(id, s"t-${id.toString.take(8)}", "", Array.fill(29)(1.toByte), "kek")
    store.createVault(v, owner.id).map(ok => assert(ok)).as(v)
  }

  withDb("金庫: 作った人は管理者になり、同じ名前は作れない。消すと同じ名前で作り直せる") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    for {
      u <- newUser(users, "作る人")
      v <- vault(store, u)
      rs <- store.roles(v.id, u.id)
      dup <- store.createVault(v.copy(id = UUID.randomUUID()), u.id)
      _ <- store.deleteVault(v.id)
      again <- store.createVault(v.copy(id = UUID.randomUUID()), u.id)
    } yield {
      assertEquals(rs, List("admin"))
      assert(!dup)
      assert(again)
    }
  }

  withDb("メンバー: グループの役割も数え、グループは名前で作る。居ないユーザーは断る") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    val g = s"g-${UUID.randomUUID().toString.take(8)}"
    for {
      a <- newUser(users, "管理する人")
      b <- newUser(users, "グループの人")
      v <- vault(store, a)
      ok <- store.setMembers(v.id, List((Some(a.id), None, "admin"), (None, Some(g), "write")))
      before <- store.roles(v.id, b.id)
      _ <- users.syncGroups(b.id, List(g))
      after <- store.roles(v.id, b.id)
      ms <- store.members(v.id)
      ng <- store.setMembers(v.id, List((Some(UUID.randomUUID()), None, "admin")))
      kept <- store.members(v.id)
    } yield {
      assert(ok)
      assertEquals(before, Nil)
      assertEquals(after, List("write"))
      assertEquals(
        ms.map(m => (m.user.map(_.name), m.group, m.role)),
        List((Some("管理する人"), None, "admin"), (None, Some(g), "write"))
      )
      assert(!ng)
      assertEquals(kept, ms)
    }
  }

  withDb("シークレット: 版を重ね、一覧・接頭辞・削除") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    def seal(s: String)(id: UUID, n: Int): Array[Byte] = s"$s:$id:$n".getBytes("UTF-8")
    for {
      u <- newUser(users, "書く人")
      v <- vault(store, u)
      a <- store.writeVersion(v.id, "prod/A", Some("説明"), "書く人", seal("1"))
      b <- store.writeVersion(v.id, "prod/A", None, "書く人", seal("2"))
      _ <- store.writeVersion(v.id, "dev/B", None, "トークン: ci", seal("x"))
      prod <- store.secrets(v.id, "prod/")
      found <- store.findSecret(v.id, "prod/A")
      (id, _, _) = found.get
      v1 <- store.versionValue(id, 1)
      vs <- store.versions(id)
      cur <- store.currentValues(v.id, "")
      _ <- store.deleteSecret(id)
      gone <- store.findSecret(v.id, "prod/A")
    } yield {
      assertEquals((a, b), ((1, true), (2, false)))
      assertEquals(prod.map(s => (s.path, s.description, s.version)), List(("prod/A", "説明", 2)))
      assertEquals(new String(v1.get, "UTF-8"), s"1:$id:1")
      assertEquals(vs.map(x => (x.version, x.current)), List((2, true), (1, false)))
      assertEquals(cur.map(_._1), List("dev/B", "prod/A"))
      assertEquals(gone, None)
    }
  }

  withDb("アクセストークン: 失効・期限切れは使えず、金庫を消すと失効する") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    val now = java.time.Instant.now()
    def hash(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))
    for {
      u <- newUser(users, "トークンの人")
      v <- vault(store, u)
      a <- store.createToken(v.id, "ci", "p", hash(s"a-${v.id}"), "prod/", false, u.id, None)
      _ <- store.createToken(v.id, "old", "p", hash(s"b-${v.id}"), "", true, u.id, Some(now.minusSeconds(1)))
      found <- store.findToken(hash(s"a-${v.id}"), now)
      expired <- store.findToken(hash(s"b-${v.id}"), now)
      list <- store.tokens(v.id)
      _ <- store.deleteVault(v.id)
      afterDelete <- store.findToken(hash(s"a-${v.id}"), now)
    } yield {
      assertEquals(found.map(t => (t.id, t.pathPrefix, t.canWrite)), Some((a.id, "prod/", false)))
      assertEquals(expired, None)
      assertEquals(list.map(_.name).sorted, List("ci", "old"))
      assertEquals(afterDelete, None)
    }
  }
}

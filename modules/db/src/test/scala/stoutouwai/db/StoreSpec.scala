package stoutouwai.db

import cats.effect.*
import cats.syntax.all.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import stoutouwai.core.*

import java.util.UUID

/** DB を使うテストの共通部分（TEST_DATABASE_URL の読み取り・マイグレーションは sbirds-lib の testkit）。 */
abstract class DbSuite extends sbirds.testkit.DbSuite("stoutouwai") {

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
    store.createVault(v, owner.id).map(r => assertEquals(r, Right(()))).as(v)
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
      assertEquals(dup, Left(ErrorCode.VaultNameTaken))
      assertEquals(again, Right(()))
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
    def seal(s: String)(k: VaultKey, id: UUID, n: Int): Option[Array[Byte]] = Some(s"$s:$id:$n".getBytes("UTF-8"))
    for {
      u <- newUser(users, "書く人")
      v <- vault(store, u)
      a <- store.writeVersion(v.id, "prod/A", Some("説明"), "書く人", seal("1"))
      b <- store.writeVersion(v.id, "prod/A", None, "書く人", seal("2"))
      _ <- store.writeVersion(v.id, "dev/B", None, "トークン: ci", seal("x"))
      prod <- store.secrets(v.id, "prod/")
      found <- store.findSecret(v.id, "prod/A")
      (id, _, _) = found.get
      v1 <- store.versionValue(v.id, id, 1)
      vs <- store.versions(id)
      cur <- store.currentValues(v.id, "")
      _ <- store.deleteSecret(id)
      gone <- store.findSecret(v.id, "prod/A")
    } yield {
      assertEquals((a, b), ((1, true), (2, false)))
      assertEquals(prod.map(s => (s.path, s.description, s.version)), List(("prod/A", "説明", 2)))
      assertEquals(new String(v1.get._2, "UTF-8"), s"1:$id:1")
      assertEquals(v1.map(_._1.kekId), Some("kek"))
      assertEquals(vs.map(x => (x.version, x.current)), List((2, true), (1, false)))
      assertEquals(cur._2.map(_._1), List("dev/B", "prod/A"))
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

  withDb("上限: 1人が作れる金庫・金庫のシークレットの数. 版は新しい方から残し、今の版でない版は消せる") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    def seal(k: VaultKey, id: UUID, n: Int): Option[Array[Byte]] = Some(s"$id:$n".getBytes("UTF-8"))
    for {
      u <- newUser(users, "たくさん作る人")
      v <- vault(store, u)
      id2 = UUID.randomUUID()
      tooMany <-
        store.createVault(Vault(id2, s"t-${id2.toString.take(8)}", "", Array.fill(29)(1.toByte), "kek"), u.id, 1)
      _ <- store.writeVersion(v.id, "A", None, "人", seal, maxSecrets = 1)
      second <- store.writeVersion(v.id, "B", None, "人", seal, maxSecrets = 1).attempt
      // 同じシークレットの新しい版は、数の上限に掛からない
      _ <- (1 to 4).toList.traverse_(_ =>
        store.writeVersion(v.id, "A", None, "人", seal, maxSecrets = 1, maxVersions = 2)
      )
      found <- store.findSecret(v.id, "A")
      (id, cur, _) = found.get
      vs <- store.versions(id)
      current <- store.deleteVersion(id, cur)
      old <- store.deleteVersion(id, cur - 1)
      again <- store.deleteVersion(id, cur - 1)
      left <- store.versions(id)
      noKey <- store.writeVersion(v.id, "A", None, "人", (_, _, _) => None).attempt
    } yield {
      assertEquals(tooMany, Left(ErrorCode.VaultTooMany))
      assertEquals(
        second.left.toOption.collect { case e: sbirds.shared.AppError => e.code },
        Some(ErrorCode.SecretTooMany)
      )
      assertEquals(cur, 5)
      assertEquals(vs.map(_.version), List(5, 4))
      assertEquals(current, Left(ErrorCode.VersionIsCurrent))
      assertEquals(old, Right(()))
      assertEquals(again, Left(ErrorCode.VersionNotFound))
      assertEquals(left.map(_.version), List(5))
      assertEquals(
        noKey.left.toOption.collect { case e: sbirds.shared.AppError => e.code },
        Some(ErrorCode.SecretDecryptFailed)
      )
    }
  }

  withDb("消したものを戻す: 残す日数を過ぎたものは一覧に出ず、戻せない") { xa =>
    val users = new UserStore(xa); val store = new VaultStore(xa)
    def seal(k: VaultKey, id: UUID, n: Int): Option[Array[Byte]] = Some(s"$id:$n".getBytes("UTF-8"))
    for {
      u <- newUser(users, "作る人")
      v <- vault(store, u)
      _ <- store.writeVersion(v.id, "OLD", None, "t", seal)
      _ <- store.writeVersion(v.id, "NEW", None, "t", seal)
      old <- store.findSecret(v.id, "OLD").map(_.get._1)
      nw <- store.findSecret(v.id, "NEW").map(_.get._1)
      _ <- store.deleteSecret(old) *> store.deleteSecret(nw)
      _ <- sql"update secret set deleted_at = now() - interval '8 days' where id = $old".update.run.transact(xa)
      listed <- store.deletedSecrets(v.id, 7)
      expired <- store.undeleteSecret(v.id, old, "t", 7)
      fresh <- store.undeleteSecret(v.id, nw, "t", 7)
      _ <- store.deleteVault(v.id)
      _ <- sql"update vault set deleted_at = now() - interval '8 days' where id = ${v.id}".update.run.transact(xa)
      vaults <- store.deletedVaults(u.id, isAdmin = false, 7)
      vaultExpired <- store.undeleteVault(v.id, 7)
    } yield {
      assertEquals(listed.map(_.path), List("NEW"))
      assertEquals(expired, Left(ErrorCode.SecretNotFound))
      assertEquals(fresh, Right("NEW"))
      assert(!vaults.exists(_._1.id == v.id))
      assertEquals(vaultExpired, Left(ErrorCode.VaultNotFound))
    }
  }

  withDb("人の APIキー: 持ち主が長くログインしていなければ使えない（サービスアカウントは使える）") { xa =>
    import doobie.implicits.*
    import doobie.postgres.implicits.*
    val users = new UserStore(xa)
    val now = java.time.Instant.now()
    def hash(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))
    for {
      u <- newUser(users, "しばらく来ない人")
      sa <- users.createService("配置")
      k = s"k-${u.id}"; ks = s"k-${sa.id}"
      _ <- users.createKey(u.id, "手元", "p", hash(k), List("read"), None)
      _ <- users.createKey(sa.id, "配置", "p", hash(ks), List("read"), None)
      fresh <- users.findKey(hash(k), now, 30)
      _ <-
        sql"update app_user set last_login_at = now() - interval '40 days' where id = ${u.id}".update.run.transact(xa)
      stale <- users.findKey(hash(k), now, 30)
      unchecked <- users.findKey(hash(k), now, 0)
      service <- users.findKey(hash(ks), now, 30)
    } yield {
      assert(fresh.isDefined)
      assertEquals(stale, None)
      assert(unchecked.isDefined)
      assert(service.isDefined)
    }
  }
}
